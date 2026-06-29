package org.jetbrains.ifed.agent.hive

import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.common.safetensors.TensorHeader
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

/**
 * Safetensors binary format:
 * [8 bytes u64 LE header_size][JSON header][binary tensor data]
 *
 * JSON header contains entries like:
 * {"field_name": {"dtype": "F32"|"F64"|"I32"|"I64", "shape": [N] or [N, M], "data_offsets": [start, end]}}
 *
 * The `__metadata__` key (if present) is ignored.
 */
object SafetensorsReader {

  fun inferSchema(path: Path): Map<String, String> {
    val tensors = SafetensorsInspector.readHeader(path)
    require(tensors.isNotEmpty()) { "Safetensors file has no tensors: $path" }
    val result = linkedMapOf<String, String>()
    for (tensor in tensors) {
      require(tensor.shape.isNotEmpty()) { "Tensor '${tensor.name}' has empty shape" }
      val elementType = mapSafetensorsDtype(tensor.dtype)
      result[tensor.name] = if (tensor.shape.size == 1) {
        elementType
      } else {
        val dims = tensor.shape.drop(1).joinToString(",")
        "${elementType}[$dims]"
      }
    }
    return result
  }

  private fun mapSafetensorsDtype(dtype: String): String = when (dtype) {
    "F32" -> "float32"
    "F64" -> "float64"
    "I32" -> "int32"
    "I64" -> "int64"
    "BOOL" -> "bool"
    "F16" -> "float16"
    "BF16" -> "bfloat16"
    "I16" -> "int16"
    "I8" -> "int8"
    "U8" -> "uint8"
    else -> error("Unsupported safetensors dtype: $dtype")
  }

  /**
   * Returns the number of records (rows) in the safetensors file.
   * Inferred from the first dimension of the first tensor's shape.
   */
  fun recordCount(path: Path): Int {
    val tensors = SafetensorsInspector.readHeader(path)
    require(tensors.isNotEmpty()) { "Safetensors file has no tensors: $path" }
    val first = tensors.first()
    require(first.shape.isNotEmpty()) { "Tensor '${first.name}' has empty shape" }
    return first.shape[0]
  }

  /**
   * Reads a safetensors file and converts column-oriented tensors to row-oriented records.
   * Each tensor with shape [N] produces scalar values per row.
   * Each tensor with shape [N, M, ...] produces list values per row.
   */
  fun readAsRecords(path: Path): Sequence<Map<String, Any>> {
    val tensors = SafetensorsInspector.readHeader(path)
    if (tensors.isEmpty()) return emptySequence()

    val numRows = tensors.first().shape[0]
    for (tensor in tensors) {
      require(tensor.shape.isNotEmpty() && tensor.shape[0] == numRows) {
        "Tensor '${tensor.name}' has inconsistent row count: ${tensor.shape[0]} vs $numRows"
      }
    }

    // Read all tensor data into memory
    val columns = FileChannel.open(path, StandardOpenOption.READ).use { channel ->
      tensors.map { tensor ->
        val dataSpan = tensor.dataEnd - tensor.dataStart
        require(dataSpan in 0..Int.MAX_VALUE.toLong()) {
          "Tensor '${tensor.name}' data span $dataSpan exceeds maximum Int size"
        }
        val dataSize = dataSpan.toInt()
        val buffer = ByteBuffer.allocate(dataSize).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(tensor.dataStart)
        channel.read(buffer)
        buffer.flip()

        val elementsPerRow = if (tensor.shape.size == 1) 1
        else tensor.shape.drop(1).fold(1) { acc, v -> acc * v }

        val isScalar = tensor.shape.size == 1

        tensor.name to readColumnValues(buffer, tensor.dtype, numRows, elementsPerRow, isScalar)
      }
    }

    return sequence {
      for (row in 0 until numRows) {
        val record = linkedMapOf<String, Any>()
        for ((name, values) in columns) {
          record[name] = values[row]
        }
        yield(record)
      }
    }
  }

  private fun readColumnValues(
    buffer: ByteBuffer,
    dtype: String,
    numRows: Int,
    elementsPerRow: Int,
    isScalar: Boolean
  ): List<Any> {
    return (0 until numRows).map { _ ->
      if (isScalar) {
        readSingleValue(buffer, dtype)
      } else {
        (0 until elementsPerRow).map { readSingleValue(buffer, dtype) }
      }
    }
  }

  private fun readSingleValue(buffer: ByteBuffer, dtype: String): Any = when (dtype) {
    "F32" -> buffer.float.toDouble()
    "F64" -> buffer.double
    "I32" -> buffer.int
    "I64" -> buffer.long
    "I16" -> buffer.short.toInt()
    "I8" -> buffer.get().toInt()
    "U8" -> (buffer.get().toInt() and 0xFF)
    "BOOL" -> buffer.get() != 0.toByte()
    "F16" -> SafetensorsInspector.halfToFloat(buffer.short).toDouble()
    "BF16" -> SafetensorsInspector.bfloat16ToFloat(buffer.short).toDouble()
    else -> error("Unsupported dtype: $dtype")
  }
}
