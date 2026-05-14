package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.io.path.exists
import kotlin.io.path.readText

enum class DataType(val safetensorsName: String, val byteSize: Int) {
  FLOAT32("F32", 4),
  FLOAT64("F64", 8),
  INT32("I32", 4),
  INT64("I64", 8),
  INT8("I8", 1),
}

data class FieldDescriptor(
  val dtype: DataType,
  val elementsPerRecord: Int = 1,
) {
  init {
    require(elementsPerRecord >= 1) { "elementsPerRecord must be >= 1" }
  }
}

data class SourceDataset(
  val param: String,
  val dataset: String,
)

data class ConverterDescriptor(
  val sourceDatasets: List<SourceDataset>,
  val isClass: Boolean,
)

data class PlanConfig(
  val modelClass: String,
  val datasets: Map<String, Map<String, FieldDescriptor>>,
  val converters: Map<String, ConverterDescriptor> = emptyMap(),
  val forwardParams: List<String> = emptyList(),
  val lossParams: List<String> = emptyList(),
  val hasContext: Boolean = false,
  val preprocessParams: List<String> = emptyList(),
  val preprocessCache: Boolean = false,
  /**
   * Hard cap on the cumulative byte size of preprocess() context tensors
   * held in CPU RAM. Both the C++ training loop and the eager `federate()`
   * abort with a clear error before exceeding this limit. Default: 4 GiB.
   */
  val preprocessContextSizeLimitBytes: Long = 4_000_000_000L,
)

fun parsePlanConfig(configJsonPath: Path): PlanConfig {
  require(configJsonPath.exists()) { "config.json not found: $configJsonPath" }
  return FederateConfigJson.parse(configJsonPath).toPlanConfig()
}

fun parsePlanConfigFromJson(jsonText: String): PlanConfig =
  FederateConfigJson.parse(jsonText).toPlanConfig()

fun metadataFieldsToSchema(fields: Map<String, String>): Map<String, FieldDescriptor> {
  val result = mutableMapOf<String, FieldDescriptor>()
  for ((name, typeName) in fields) {
    val dtype = when (typeName) {
      "kotlin.Float" -> DataType.FLOAT32
      "kotlin.Double" -> DataType.FLOAT64
      "kotlin.Int" -> DataType.INT32
      "kotlin.Long" -> DataType.INT64
      "kotlin.String" -> DataType.INT8
      else -> continue
    }
    result[name] = FieldDescriptor(dtype)
  }
  return result
}

private data class StringColumnData(
  val data: ByteArray,
  val offsets: LongArray,
  val numRecords: Long,
)

/**
 * Materializes a DatasetReader into safetensors format.
 * Each field becomes a named tensor: shape numRecords for scalars,
 * [numRecords, elementsPerRecord] for vectors.
 *
 * Uses [DatasetReader.count] to pre-allocate column arrays, then streams
 * records via [DatasetReader.iterate]. The actual record count from iterate()
 * is used for the safetensors header — count() and iterate() may disagree
 * if the underlying storage is modified concurrently (e.g. retention or appends).
 */
object DatasetMaterializer {

  /**
   * Materialize a DatasetReader into a safetensors file.
   * Returns the number of records written.
   */
  suspend fun materialize(
    reader: DatasetReader,
    schema: Map<String, FieldDescriptor>,
    outputPath: Path,
  ): Long = withContext(Dispatchers.IO) {
    require(schema.isNotEmpty()) { "schema must not be empty" }
    val count = reader.count()
    require(count <= Int.MAX_VALUE) { "Dataset too large: $count records exceeds Int.MAX_VALUE" }
    val estimatedRecords = count.toInt()

    val numericFields = schema.filter { (_, desc) -> desc.dtype != DataType.INT8 }
    val stringFields = schema.filter { (_, desc) -> desc.dtype == DataType.INT8 }

    val sortedNumeric = numericFields.entries.sortedBy { it.key }
    val sortedString = stringFields.entries.sortedBy { it.key }

    Files.createDirectories(outputPath.parent)

    // Pre-allocate column arrays for numeric fields
    var columns = sortedNumeric.map { (_, desc) ->
      val totalElements = estimatedRecords * desc.elementsPerRecord
      allocateColumn(desc.dtype, totalElements)
    }
    var capacity = estimatedRecords

    // String accumulators: byte data + offsets per field
    val stringDataStreams = sortedString.map { ByteArrayOutputStream() }
    val stringOffsetLists = sortedString.map { arrayListOf(0L) }

    // Single-pass: stream records into column arrays
    val indices = IntArray(sortedNumeric.size)
    var numRecords = 0L
    for (record in reader.iterate()) {
      // Grow numeric columns if iterate() yields more records than count() estimated
      if (numRecords.toInt() >= capacity) {
        capacity = maxOf(capacity * 2, 16)
        columns = columns.mapIndexed { colIdx, col ->
          resizeColumn(col, sortedNumeric[colIdx].value, capacity)
        }
      }
      for ((colIdx, entry) in sortedNumeric.withIndex()) {
        val (name, desc) = entry
        for (v in fieldValues(record, name, desc)) {
          writeToColumn(columns[colIdx], indices[colIdx], desc.dtype, toNumber(v, name), name)
          indices[colIdx]++
        }
      }
      for ((sIdx, entry) in sortedString.withIndex()) {
        val (name, _) = entry
        val value = record.fields[name]
        val str = (value as? String) ?: ""
        val bytes = str.toByteArray(Charsets.UTF_8)
        stringDataStreams[sIdx].write(bytes)
        stringOffsetLists[sIdx].add(stringOffsetLists[sIdx].last() + bytes.size)
      }
      numRecords++
    }

    // Trim numeric columns if iterate() yielded fewer records than allocated
    if (numRecords.toInt() != capacity) {
      columns = columns.mapIndexed { colIdx, col ->
        resizeColumn(col, sortedNumeric[colIdx].value, numRecords.toInt())
      }
    }

    // Build string column data
    val stringColumns = mutableMapOf<String, StringColumnData>()
    for ((sIdx, entry) in sortedString.withIndex()) {
      val (name, _) = entry
      stringColumns[name] = StringColumnData(
        data = stringDataStreams[sIdx].toByteArray(),
        offsets = stringOffsetLists[sIdx].toLongArray(),
        numRecords = numRecords,
      )
    }

    // Write safetensors using actual record count (numeric only)
    writeSafetensors(outputPath, numRecords, sortedNumeric, columns)

    // Write string columns to sidecar files
    val baseName = outputPath.fileName.toString().removeSuffix(".safetensors")
    for ((name, sc) in stringColumns) {
      val stringsPath = outputPath.resolveSibling("$baseName.$name.strings")
      Files.write(stringsPath, sc.data)
      val offsetsPath = outputPath.resolveSibling("$baseName.$name.offsets")
      val buf = ByteBuffer.allocate(sc.offsets.size * 8).order(ByteOrder.LITTLE_ENDIAN)
      for (o in sc.offsets) buf.putLong(o)
      Files.write(offsetsPath, buf.array())
    }
    numRecords
  }

  /**
   * Materialize from a preloaded list. Convenience for tests.
   */
  suspend fun materialize(
    records: List<DatasetRecord>,
    schema: Map<String, FieldDescriptor>,
    outputPath: Path,
  ): Long {
    val reader = object : DatasetReader {
      override suspend fun count(): Long = records.size.toLong()
      override suspend fun iterate(): Sequence<DatasetRecord> = records.asSequence()
      override fun close() {}
    }
    return materialize(reader, schema, outputPath)
  }

  private fun allocateColumn(dtype: DataType, totalElements: Int): Any = when (dtype) {
    DataType.FLOAT32 -> FloatArray(totalElements)
    DataType.FLOAT64 -> DoubleArray(totalElements)
    DataType.INT32 -> IntArray(totalElements)
    DataType.INT64 -> LongArray(totalElements)
    DataType.INT8 -> error("INT8 columns use offset-based string encoding")
  }

  private fun resizeColumn(column: Any, desc: FieldDescriptor, newCapacity: Int): Any {
    val newSize = newCapacity * desc.elementsPerRecord
    return when (column) {
      is FloatArray -> column.copyOf(newSize)
      is DoubleArray -> column.copyOf(newSize)
      is IntArray -> column.copyOf(newSize)
      is LongArray -> column.copyOf(newSize)
      else -> error("Unknown column type: ${column::class}")
    }
  }

  private fun writeToColumn(column: Any, index: Int, dtype: DataType, value: Number, fieldName: String) {
    when (dtype) {
      DataType.FLOAT32 -> (column as FloatArray)[index] = value.toFloat()
      DataType.FLOAT64 -> (column as DoubleArray)[index] = value.toDouble()
      DataType.INT32 -> {
        val long = value.toLong()
        require(long in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) {
          "Field '$fieldName': value $long overflows INT32"
        }
        (column as IntArray)[index] = long.toInt()
      }

      DataType.INT64 -> (column as LongArray)[index] = value.toLong()
      DataType.INT8 -> error("INT8 columns use offset-based string encoding")
    }
  }

  private fun writeSafetensors(
    outputPath: Path,
    numRecords: Long,
    sortedNumericFields: List<Map.Entry<String, FieldDescriptor>>,
    numericColumns: List<Any>,
  ) {
    val tmpPath = outputPath.resolveSibling("${outputPath.fileName}.tmp")
    try {
      data class TensorEntry(
        val name: String,
        val dtype: String,
        val shape: String,
        val nbytes: Long,
      )

      val entries = mutableListOf<TensorEntry>()
      for (entry in sortedNumericFields) {
        val (name, desc) = entry
        val nbytes = numRecords * desc.elementsPerRecord * desc.dtype.byteSize
        val shape = if (desc.elementsPerRecord == 1) "[$numRecords]" else "[$numRecords,${desc.elementsPerRecord}]"
        entries.add(TensorEntry(name, desc.dtype.safetensorsName, shape, nbytes))
      }
      entries.sortBy { it.name }

      val headerEntries = mutableListOf<String>()
      var dataOffset = 0L
      for (te in entries) {
        headerEntries.add(
          "\"${te.name}\":{\"dtype\":\"${te.dtype}\",\"shape\":${te.shape},\"data_offsets\":[$dataOffset,${dataOffset + te.nbytes}]}"
        )
        dataOffset += te.nbytes
      }
      val headerBytes = "{${headerEntries.joinToString(",")}}".toByteArray(Charsets.UTF_8)

      val numericByName = sortedNumericFields.withIndex().associate { (idx, entry) -> entry.key to numericColumns[idx] }

      BufferedOutputStream(Files.newOutputStream(tmpPath), 256 * 1024).use { out ->
        val sizeBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        sizeBuf.putLong(headerBytes.size.toLong())
        out.write(sizeBuf.array())
        out.write(headerBytes)

        val scratch = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        for (te in entries) {
          val col = numericByName[te.name]!!
          val desc = sortedNumericFields.first { it.key == te.name }.value
          writeColumn(out, col, desc.dtype, scratch)
        }
      }

      Files.move(tmpPath, outputPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (e: Exception) {
      Files.deleteIfExists(tmpPath)
      throw e
    }
  }

  private fun fieldValues(record: DatasetRecord, name: String, desc: FieldDescriptor): List<Any?> {
    val value = record.fields[name]
    if (value == null) throw IllegalArgumentException("Field '$name': missing from record")
    if (desc.elementsPerRecord == 1) {
      if (value is List<*>) {
        throw IllegalArgumentException(
          "Field '$name': expected scalar value for elementsPerRecord=1, got List of size ${value.size}",
        )
      }
      return listOf(value)
    }
    val list = value as? List<*>
      ?: throw IllegalArgumentException(
        "Field '$name': expected List for elementsPerRecord=${desc.elementsPerRecord}, got ${value::class.simpleName}",
      )
    require(list.size == desc.elementsPerRecord) {
      "Field '$name': expected ${desc.elementsPerRecord} elements, got ${list.size}"
    }
    return list
  }

  private fun writeColumn(out: BufferedOutputStream, column: Any, dtype: DataType, scratch: ByteBuffer) {
    when (dtype) {
      DataType.FLOAT32 -> for (v in column as FloatArray) {
        scratch.clear(); scratch.putFloat(v); out.write(scratch.array(), 0, 4)
      }

      DataType.FLOAT64 -> for (v in column as DoubleArray) {
        scratch.clear(); scratch.putDouble(v); out.write(scratch.array(), 0, 8)
      }

      DataType.INT32 -> for (v in column as IntArray) {
        scratch.clear(); scratch.putInt(v); out.write(scratch.array(), 0, 4)
      }

      DataType.INT64 -> for (v in column as LongArray) {
        scratch.clear(); scratch.putLong(v); out.write(scratch.array(), 0, 8)
      }

      DataType.INT8 -> error("INT8 columns use offset-based string encoding")
    }
  }

  private fun toNumber(v: Any?, field: String): Number = v as? Number
    ?: throw IllegalArgumentException(
      "Field '$field': expected numeric, got ${v?.let { it::class.simpleName } ?: "null"}",
    )
}
