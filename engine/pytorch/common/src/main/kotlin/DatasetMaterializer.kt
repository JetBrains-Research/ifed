package org.jetbrains.ifed.engine.pytorch.common

import org.jetbrains.ifed.engine.api.common.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetEnumValue
import java.io.BufferedOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

enum class DataType(val safetensorsName: String, val byteSize: Int) {
  FLOAT16("F16", 2),
  BFLOAT16("BF16", 2),
  FLOAT32("F32", 4),
  FLOAT64("F64", 8),
  INT8("I8", 1),
  INT16("I16", 2),
  INT32("I32", 4),
  INT64("I64", 8),
  UINT8("U8", 1),
  BOOL("BOOL", 1),
  STRING("", 0), // variable-width: encoded as __offsets__/__data__ tensor pair
}

data class FieldDescriptor(
  val dtype: DataType,
  val elementsPerRecord: Int = 1,
  val categorical: Boolean = false,
  val shape: List<Int>? = null,
) {
  init {
    require(elementsPerRecord >= 1) { "elementsPerRecord must be >= 1" }
    require(dtype != DataType.STRING || elementsPerRecord == 1) {
      "string fields must be scalar (elementsPerRecord == 1)"
    }
  }
}

/**
 * Materializes a DatasetReader into safetensors format.
 * Each numeric field becomes a named tensor: shape numRecords for scalars,
 * [numRecords, elementsPerRecord] for vectors. String fields become a pair of
 * `<name>.__offsets__` (I64, length numRecords+1) and `<name>.__data__` (U8)
 * tensors, with the base name listed under the `string_columns` metadata key.
 * Categorical fields are stored as I64 and listed under `categorical_columns`.
 *
 * Uses [DatasetReader.count] to pre-allocate column arrays, then streams
 * records via [DatasetReader.iterate]. The actual record count from iterate()
 * is used for the safetensors header — count() and iterate() may disagree
 * if the underlying storage is modified concurrently (e.g. retention or appends).
 */
object DatasetMaterializer {

  fun defaultLimitBytes(): Long = System.getProperty("ifed.worker.materializationLimitBytes")?.let {
    requireNotNull(it.toLongOrNull()?.takeIf { bytes -> bytes > 0 }) { "Invalid materialization memory budget" }
  } ?: (Runtime.getRuntime().maxMemory() / 2)

  /**
   * Materialize a DatasetReader into a safetensors file.
   * Returns the number of records written.
   */
  suspend fun materialize(
    reader: DatasetReader,
    schema: Map<String, FieldDescriptor>,
    outputPath: Path,
    maxMemoryBytes: Long = defaultLimitBytes(),
    datasetName: String? = null,
  ): Long = withContext(Dispatchers.IO) {
    require(schema.isNotEmpty()) { "schema must not be empty" }
    val memory = MaterializationMemory(schema, maxMemoryBytes)
    val estimatedRecords = memory.capacity(reader.count())
    memory.checkAllocation(estimatedRecords)
    val sortedFields = schema.entries.sortedBy { it.key }
    Files.createDirectories(outputPath.parent)

    // Pre-allocate column arrays
    var columns = sortedFields.map { (_, desc) ->
      val totalElements = memory.elements(estimatedRecords, desc)
      allocateColumn(desc.dtype, totalElements)
    }
    var capacity = estimatedRecords
    // allocated only for a column that actually sees a null, so a dense dataset pays nothing
    val nullMasks = arrayOfNulls<ByteArray>(sortedFields.size)

    // Single-pass: stream records into column arrays
    val indices = IntArray(sortedFields.size)
    var numRecords = 0L
    for (record in reader.iterate()) {
      if (numRecords >= memory.maxRecords) throw DatasetSizeLimitException()
      // Growth accounts for old and new arrays being live together.
      if (numRecords >= capacity) {
        val nextCapacity = minOf(memory.maxRecords.toLong(), maxOf(capacity.toLong() * 2, 16)).toInt()
        memory.checkAllocation(nextCapacity, growing = true)
        capacity = nextCapacity
        columns = columns.mapIndexed { colIdx, col ->
          resizeColumn(col, memory.elements(capacity, sortedFields[colIdx].value))
        }
        for (colIdx in nullMasks.indices) nullMasks[colIdx] = nullMasks[colIdx]?.copyOf(capacity)
      }
      for ((colIdx, entry) in sortedFields.withIndex()) {
        val (name, desc) = entry
        try {
          val values = fieldValues(record, name, desc)
          if (values == null) {
            // the value slot keeps the zero it was allocated with; the mask is what tells the plan
            val mask = nullMasks[colIdx] ?: ByteArray(capacity).also { nullMasks[colIdx] = it }
            mask[numRecords.toInt()] = 1
            indices[colIdx] += desc.elementsPerRecord
            continue
          }
          for (v in values) {
            if (desc.dtype == DataType.STRING) memory.retainString(asString(v, name))
            writeToColumn(columns[colIdx], indices[colIdx], desc.dtype, v, name)
            indices[colIdx]++
          }
        } catch (e: IllegalArgumentException) {
          if (e is DiagnosedFailure) throw e
          val expectedShape = desc.shape?.map { it.toLong() }
            ?: if (desc.elementsPerRecord == 1) emptyList() else listOf(desc.elementsPerRecord.toLong())
          val observation = FieldObservation(DiagnosticField(DiagnosticSubject.DATASET_FIELD, datasetName, name),
            TensorDescription(DiagnosticType.valueOf(desc.dtype.name), expectedShape), describeDiagnosticValue(record.fields[name]))
          val context = FailureContext(null, listOf(observation))
          if (!context.valid()) throw e
          throw DatasetFieldFailure(context, ExecutionStage.DATASET_MATERIALIZATION, e)
        }
      }
      numRecords++
    }

    // Write safetensors using actual record count
    writeSafetensors(outputPath, numRecords, sortedFields, columns, nullMasks, memory)
    numRecords
  }

  /**
   * Materialize from a preloaded list. Convenience for tests.
   */
  suspend fun materialize(
    records: List<DatasetRecord>,
    schema: Map<String, FieldDescriptor>,
    outputPath: Path,
    maxMemoryBytes: Long = defaultLimitBytes(),
  ): Long {
    val reader = object : DatasetReader {
      override suspend fun count(): Long = records.size.toLong()
      override suspend fun iterate(): Sequence<DatasetRecord> = records.asSequence()
      override fun close() {}
    }
    return materialize(reader, schema, outputPath, maxMemoryBytes)
  }

  private fun allocateColumn(dtype: DataType, totalElements: Int): Any = when (dtype) {
    DataType.FLOAT32 -> FloatArray(totalElements)
    DataType.FLOAT64 -> DoubleArray(totalElements)
    DataType.FLOAT16, DataType.BFLOAT16, DataType.INT16 -> ShortArray(totalElements)
    DataType.INT8, DataType.UINT8, DataType.BOOL -> ByteArray(totalElements)
    DataType.INT32 -> IntArray(totalElements)
    DataType.INT64 -> LongArray(totalElements)
    DataType.STRING -> arrayOfNulls<String>(totalElements)
  }

  private fun resizeColumn(column: Any, newSize: Int): Any {
    return when (column) {
      is FloatArray -> column.copyOf(newSize)
      is DoubleArray -> column.copyOf(newSize)
      is ShortArray -> column.copyOf(newSize)
      is ByteArray -> column.copyOf(newSize)
      is IntArray -> column.copyOf(newSize)
      is LongArray -> column.copyOf(newSize)
      is Array<*> -> column.copyOf(newSize)
      else -> error("Unknown column type: ${column::class}")
    }
  }

  private fun writeToColumn(column: Any, index: Int, dtype: DataType, value: Any?, field: String) {
    when (dtype) {
      DataType.FLOAT32 -> (column as FloatArray)[index] = asNumber(value, field).toFloat()
      DataType.FLOAT64 -> (column as DoubleArray)[index] = asNumber(value, field).toDouble()
      DataType.FLOAT16 -> (column as ShortArray)[index] = floatToHalf(asNumber(value, field).toFloat())
      DataType.BFLOAT16 -> (column as ShortArray)[index] = floatToBf16(asNumber(value, field).toFloat())
      DataType.INT8 -> (column as ByteArray)[index] = intInRange(value, field, "INT8", Byte.MIN_VALUE.toLong(), Byte.MAX_VALUE.toLong()).toByte()
      DataType.INT16 -> (column as ShortArray)[index] = intInRange(value, field, "INT16", Short.MIN_VALUE.toLong(), Short.MAX_VALUE.toLong()).toShort()
      DataType.INT32 -> (column as IntArray)[index] = intInRange(value, field, "INT32", Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
      DataType.INT64 -> (column as LongArray)[index] = asNumber(value, field).toLong()
      DataType.UINT8 -> (column as ByteArray)[index] = intInRange(value, field, "UINT8", 0, 255).toByte()
      DataType.BOOL -> (column as ByteArray)[index] = if (asBoolean(value, field)) 1 else 0
      DataType.STRING -> {
        @Suppress("UNCHECKED_CAST")
        (column as Array<String?>)[index] = asString(value, field)
      }
    }
  }

  private fun writeSafetensors(
    outputPath: Path,
    numRecords: Long,
    sortedFields: List<Map.Entry<String, FieldDescriptor>>,
    columns: List<Any>,
    nullMasks: Array<ByteArray?>,
    memory: MaterializationMemory,
  ) {
    val n = numRecords.toInt()
    val outputs = mutableListOf<OutputTensor>()
    val stringColumns = mutableListOf<String>()
    val categoricalColumns = mutableListOf<String>()
    val nullColumns = mutableListOf<String>()

    for ((idx, entry) in sortedFields.withIndex()) {
      val (name, desc) = entry
      val column = columns[idx]
      if (desc.dtype == DataType.STRING) {
        stringColumns.add(name)
        @Suppress("UNCHECKED_CAST")
        val strings = column as Array<String?>
        var totalBytes = 0L
        for (i in 0 until n) {
          val value = strings[i] ?: ""
          memory.checkEncoding(value.length)
          totalBytes = checkedSizeAdd(totalBytes, utf8Size(value))
        }
        outputs.add(
          OutputTensor("$name.__offsets__", DataType.INT64.safetensorsName, "[${numRecords + 1}]", (numRecords + 1) * DataType.INT64.byteSize) { out, scratch ->
            var offset = 0L
            scratch.clear(); scratch.putLong(offset); out.write(scratch.array(), 0, 8)
            for (i in 0 until n) {
              offset = checkedSizeAdd(offset, utf8Size(strings[i] ?: ""))
              scratch.clear(); scratch.putLong(offset); out.write(scratch.array(), 0, 8)
            }
          },
        )
        outputs.add(
          OutputTensor("$name.__data__", DataType.UINT8.safetensorsName, "[$totalBytes]", totalBytes) { out, _ ->
            for (i in 0 until n) out.write((strings[i] ?: "").toByteArray(Charsets.UTF_8))
          },
        )
      } else {
        if (desc.categorical) categoricalColumns.add(name)
        val nbytes = checkedSizeMultiply(checkedSizeMultiply(numRecords, desc.elementsPerRecord.toLong()), desc.dtype.byteSize.toLong())
        val shape = if (desc.elementsPerRecord == 1) "[$numRecords]" else "[$numRecords,${desc.elementsPerRecord}]"
        outputs.add(
          OutputTensor(name, desc.dtype.safetensorsName, shape, nbytes) { out, scratch ->
            writeNumericColumn(out, column, desc.dtype, memory.elements(n, desc), scratch)
          },
        )
      }
    }

    for ((idx, entry) in sortedFields.withIndex()) {
      val mask = nullMasks[idx] ?: continue
      val name = entry.key
      nullColumns.add(name)
      outputs.add(
        OutputTensor("$name.__null__", DataType.BOOL.safetensorsName, "[$numRecords]", numRecords) { out, _ ->
          out.write(mask, 0, n)
        },
      )
    }

    val metadata = LinkedHashMap<String, String>()
    if (nullColumns.isNotEmpty()) metadata["null_columns"] = nullColumns.sorted().joinToString(",")
    if (stringColumns.isNotEmpty()) metadata["string_columns"] = stringColumns.sorted().joinToString(",")
    if (categoricalColumns.isNotEmpty()) metadata["categorical_columns"] = categoricalColumns.sorted().joinToString(",")

    val ordered = outputs.sortedBy { it.name }

    val tmpPath = outputPath.resolveSibling("${outputPath.fileName}.tmp")
    try {
      val headerEntries = mutableListOf<String>()
      if (metadata.isNotEmpty()) {
        val metaJson = metadata.entries.joinToString(",") { "\"${it.key}\":\"${it.value}\"" }
        headerEntries.add("\"__metadata__\":{$metaJson}")
      }
      var dataOffset = 0L
      for (t in ordered) {
        headerEntries.add(
          "\"${t.name}\":{\"dtype\":\"${t.safetensorsName}\",\"shape\":${t.shape},\"data_offsets\":[$dataOffset,${checkedSizeAdd(dataOffset, t.byteCount)}]}",
        )
        dataOffset = checkedSizeAdd(dataOffset, t.byteCount)
      }
      val headerBytes = "{${headerEntries.joinToString(",")}}".toByteArray(Charsets.UTF_8)

      BufferedOutputStream(Files.newOutputStream(tmpPath), 256 * 1024).use { out ->
        val sizeBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        sizeBuf.putLong(headerBytes.size.toLong())
        out.write(sizeBuf.array())
        out.write(headerBytes)

        val scratch = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
        for (t in ordered) {
          t.write(out, scratch)
        }
      }

      Files.move(tmpPath, outputPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
    } catch (e: Exception) {
      Files.deleteIfExists(tmpPath)
      throw e
    }
  }

  private class OutputTensor(
    val name: String,
    val safetensorsName: String,
    val shape: String,
    val byteCount: Long,
    val write: (BufferedOutputStream, ByteBuffer) -> Unit,
  )

  // null means the field is absent or null for this record, which the caller records in the null mask
  private fun fieldValues(record: DatasetRecord, name: String, desc: FieldDescriptor): List<Any?>? {
    val value = record.fields[name] ?: return null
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

  private fun utf8Size(value: String): Long {
    var bytes = 0L
    var i = 0
    while (i < value.length) {
      val ch = value[i++]
      bytes += when {
        ch.code < 0x80 -> 1
        ch.code < 0x800 -> 2
        ch.isHighSurrogate() && i < value.length && value[i].isLowSurrogate() -> { i++; 4 }
        ch.isSurrogate() -> 1
        else -> 3
      }
    }
    return bytes
  }

  private fun writeNumericColumn(out: BufferedOutputStream, column: Any, dtype: DataType, elements: Int, scratch: ByteBuffer) {
    when (dtype) {
      DataType.FLOAT32 -> for (i in 0 until elements) {
        val v = (column as FloatArray)[i]
        scratch.clear(); scratch.putFloat(v); out.write(scratch.array(), 0, 4)
      }

      DataType.FLOAT64 -> for (i in 0 until elements) {
        val v = (column as DoubleArray)[i]
        scratch.clear(); scratch.putDouble(v); out.write(scratch.array(), 0, 8)
      }

      DataType.FLOAT16, DataType.BFLOAT16, DataType.INT16 -> for (i in 0 until elements) {
        val v = (column as ShortArray)[i]
        scratch.clear(); scratch.putShort(v); out.write(scratch.array(), 0, 2)
      }

      DataType.INT8, DataType.UINT8, DataType.BOOL -> for (i in 0 until elements) {
        val v = (column as ByteArray)[i]
        out.write(v.toInt())
      }

      DataType.INT32 -> for (i in 0 until elements) {
        val v = (column as IntArray)[i]
        scratch.clear(); scratch.putInt(v); out.write(scratch.array(), 0, 4)
      }

      DataType.INT64 -> for (i in 0 until elements) {
        val v = (column as LongArray)[i]
        scratch.clear(); scratch.putLong(v); out.write(scratch.array(), 0, 8)
      }

      DataType.STRING -> error("string columns are serialized separately")
    }
  }

  private fun asNumber(v: Any?, field: String): Number = when (v) {
    is Number -> v
    is UByte -> v.toInt()
    is UShort -> v.toInt()
    is UInt -> v.toLong()
    is Char -> v.code
    is Enum<*> -> v.ordinal
    is DatasetEnumValue -> v.ordinal
    else -> throw IllegalArgumentException(
      "Field '$field': expected numeric, got ${v?.let { it::class.simpleName } ?: "null"}",
    )
  }

  private fun asBoolean(v: Any?, field: String): Boolean = when (v) {
    is Boolean -> v
    is Number -> v.toDouble() != 0.0
    else -> throw IllegalArgumentException(
      "Field '$field': expected boolean, got ${v?.let { it::class.simpleName } ?: "null"}",
    )
  }

  private fun asString(v: Any?, field: String): String = v as? String
    ?: throw IllegalArgumentException(
      "Field '$field': expected string, got ${v?.let { it::class.simpleName } ?: "null"}",
    )

  private fun intInRange(value: Any?, field: String, typeName: String, min: Long, max: Long): Long {
    val long = asNumber(value, field).toLong()
    require(long in min..max) { "Field '$field': value $long overflows $typeName range [$min, $max]" }
    return long
  }

  // IEEE 754 binary16 (round-to-nearest-even); Java 17 has no Float.floatToFloat16.
  private fun floatToHalf(value: Float): Short {
    val bits = value.toRawBits()
    val sign = (bits ushr 16) and 0x8000
    val mantissa = bits and 0x7FFFFF
    val expField = (bits ushr 23) and 0xFF

    if (expField == 0xFF) {
      return (if (mantissa != 0) sign or 0x7E00 else sign or 0x7C00).toShort()
    }

    val halfExp = expField - 127 + 15
    if (halfExp >= 0x1F) {
      return (sign or 0x7C00).toShort()
    }
    if (halfExp <= 0) {
      if (halfExp < -10) return sign.toShort()
      val significand = mantissa or 0x800000
      return (sign or roundShiftRNE(significand, 14 - halfExp)).toShort()
    }
    return (sign or ((halfExp shl 10) + roundShiftRNE(mantissa, 13))).toShort()
  }

  private fun roundShiftRNE(value: Int, shift: Int): Int {
    val half = 1 shl (shift - 1)
    val mask = (1 shl shift) - 1
    val rem = value and mask
    val result = value ushr shift
    return if (rem > half || (rem == half && (result and 1) == 1)) result + 1 else result
  }

  // bfloat16 = top 16 bits of float32 (round-to-nearest-even); NaN kept non-quiet.
  private fun floatToBf16(value: Float): Short {
    val bits = value.toRawBits()
    if (value.isNaN()) return ((bits ushr 16) or 0x0040).toShort()
    val rounding = 0x7FFF + ((bits ushr 16) and 1)
    return ((bits + rounding) ushr 16).toShort()
  }
}
