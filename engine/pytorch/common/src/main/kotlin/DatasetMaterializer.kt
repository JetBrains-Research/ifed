package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import java.io.BufferedOutputStream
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
}

data class FieldDescriptor(
  val dtype: DataType,
  val elementsPerRecord: Int = 1,
) {
  init {
    require(elementsPerRecord >= 1) { "elementsPerRecord must be >= 1" }
  }
}

data class BuilderDescriptor(
  val baseDataset: String?,
  val outputSchema: Map<String, FieldDescriptor>,
  val baseSchema: Map<String, FieldDescriptor> = emptyMap(),
)

data class PlanConfig(
  val modelClass: String,
  val datasets: Map<String, Map<String, FieldDescriptor>>,
  val builders: Map<String, BuilderDescriptor> = emptyMap(),
  val forwardParams: List<String> = emptyList(),
  val lossParams: List<String> = emptyList(),
  val hasContext: Boolean = false,
  /** Dotted prefixes (e.g. "ref_model.") matched via startswith in C++. */
  val excludeParamPrefixes: List<String> = emptyList(),
  /** Exact parameter names matched via equality in C++. */
  val excludeParamExact: List<String> = emptyList(),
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
    val sortedFields = schema.entries.sortedBy { it.key }
    Files.createDirectories(outputPath.parent)

    // Pre-allocate column arrays
    var columns = sortedFields.map { (_, desc) ->
      val totalElements = estimatedRecords * desc.elementsPerRecord
      allocateColumn(desc.dtype, totalElements)
    }
    var capacity = estimatedRecords

    // Single-pass: stream records into column arrays
    val indices = IntArray(sortedFields.size)
    var numRecords = 0L
    for (record in reader.iterate()) {
      // Grow if iterate() yields more records than count() estimated
      if (numRecords.toInt() >= capacity) {
        capacity = maxOf(capacity * 2, 16)
        columns = columns.mapIndexed { colIdx, col ->
          resizeColumn(col, sortedFields[colIdx].value, capacity)
        }
      }
      for ((colIdx, entry) in sortedFields.withIndex()) {
        val (name, desc) = entry
        for (v in fieldValues(record, name, desc)) {
          writeToColumn(columns[colIdx], indices[colIdx], desc.dtype, toNumber(v, name), name)
          indices[colIdx]++
        }
      }
      numRecords++
    }

    // Trim if iterate() yielded fewer records than allocated
    if (numRecords.toInt() != capacity) {
      columns = columns.mapIndexed { colIdx, col ->
        resizeColumn(col, sortedFields[colIdx].value, numRecords.toInt())
      }
    }

    // Write safetensors using actual record count
    writeSafetensors(outputPath, numRecords, sortedFields, columns)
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
    }
  }

  private fun writeSafetensors(
    outputPath: Path,
    numRecords: Long,
    sortedFields: List<Map.Entry<String, FieldDescriptor>>,
    columns: List<Any>,
  ) {
    val tmpPath = outputPath.resolveSibling("${outputPath.fileName}.tmp")
    try {
      // Build safetensors header
      val headerEntries = mutableListOf<String>()
      var dataOffset = 0L
      for ((_, entry) in sortedFields.withIndex()) {
        val (name, desc) = entry
        val nbytes = numRecords * desc.elementsPerRecord * desc.dtype.byteSize
        val shape = if (desc.elementsPerRecord == 1) "[$numRecords]" else "[$numRecords,${desc.elementsPerRecord}]"
        headerEntries.add(
          "\"$name\":{\"dtype\":\"${desc.dtype.safetensorsName}\",\"shape\":$shape,\"data_offsets\":[$dataOffset,${dataOffset + nbytes}]}"
        )
        dataOffset += nbytes
      }
      val headerBytes = "{${headerEntries.joinToString(",")}}".toByteArray(Charsets.UTF_8)

      BufferedOutputStream(Files.newOutputStream(tmpPath), 256 * 1024).use { out ->
        val sizeBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        sizeBuf.putLong(headerBytes.size.toLong())
        out.write(sizeBuf.array())
        out.write(headerBytes)

        val scratch = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        for ((idx, entry) in sortedFields.withIndex()) {
          writeColumn(out, columns[idx], entry.value.dtype, scratch)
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
      ?: throw IllegalArgumentException("Field '$name': missing from record")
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
    }
  }

  private fun toNumber(v: Any?, field: String): Number = v as? Number
    ?: throw IllegalArgumentException(
      "Field '$field': expected numeric, got ${v?.let { it::class.simpleName } ?: "null"}",
    )
}
