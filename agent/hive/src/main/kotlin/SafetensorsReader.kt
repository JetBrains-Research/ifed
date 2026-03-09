package org.jetbrains.ifed.agent.hive

import com.fasterxml.jackson.databind.ObjectMapper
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

  private const val MAX_HEADER_SIZE = 100_000_000L // 100 MB

  private val objectMapper = ObjectMapper()

  private data class TensorInfo(
    val name: String,
    val dtype: String,
    val shape: List<Int>,
    val dataStart: Long,
    val dataEnd: Long,
  )

  private fun bytesPerElement(dtype: String): Int = when (dtype) {
    "F32", "I32" -> 4
    "F64", "I64" -> 8
    "F16", "BF16" -> 2
    "I16" -> 2
    "I8", "U8", "BOOL" -> 1
    else -> error("Unsupported safetensors dtype: $dtype")
  }

  private fun parseHeader(path: Path): Pair<Long, List<TensorInfo>> {
    FileChannel.open(path, StandardOpenOption.READ).use { channel ->
      val sizeBuffer = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
      channel.read(sizeBuffer)
      sizeBuffer.flip()
      val headerSize = sizeBuffer.long
      require(headerSize in 0..MAX_HEADER_SIZE) {
        "Safetensors header size $headerSize exceeds maximum allowed ($MAX_HEADER_SIZE bytes)"
      }

      val headerBuffer = ByteBuffer.allocate(headerSize.toInt())
      channel.read(headerBuffer)
      headerBuffer.flip()
      val headerJson = String(headerBuffer.array(), Charsets.UTF_8)

      val mapper = objectMapper
      val root = mapper.readTree(headerJson)

      val dataOffset = 8 + headerSize
      val tensors = mutableListOf<TensorInfo>()
      val fieldNames = root.fieldNames()
      while (fieldNames.hasNext()) {
        val name = fieldNames.next()
        if (name == "__metadata__") continue
        val value = root.get(name)
        val dtype = value.get("dtype").asText()
        val shapeNode = value.get("shape")
        val shape = (0 until shapeNode.size()).map { shapeNode.get(it).asInt() }
        val offsets = value.get("data_offsets")
        val start = offsets.get(0).asLong()
        val end = offsets.get(1).asLong()
        tensors.add(TensorInfo(name, dtype, shape, dataOffset + start, dataOffset + end))
      }
      return Pair(dataOffset, tensors)
    }
  }

  /**
   * Returns the number of records (rows) in the safetensors file.
   * Inferred from the first dimension of the first tensor's shape.
   */
  fun recordCount(path: Path): Int {
    val (_, tensors) = parseHeader(path)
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
    val (_, tensors) = parseHeader(path)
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
    "F16" -> halfToFloat(buffer.short).toDouble()
    "BF16" -> bfloat16ToFloat(buffer.short).toDouble()
    else -> error("Unsupported dtype: $dtype")
  }

  private fun halfToFloat(bits: Short): Float {
    val h = bits.toInt() and 0xFFFF
    val s = (h ushr 15) and 1
    val e = (h ushr 10) and 0x1F
    val m = h and 0x3FF
    val floatBits = when {
      e == 0 -> if (m == 0) s shl 31 else {
        // subnormal
        var mantissa = m
        var exp = -14 + 127
        while (mantissa and 0x400 == 0) { mantissa = mantissa shl 1; exp-- }
        mantissa = mantissa and 0x3FF
        (s shl 31) or (exp shl 23) or (mantissa shl 13)
      }
      e == 31 -> (s shl 31) or (0xFF shl 23) or (m shl 13)
      else -> (s shl 31) or ((e - 15 + 127) shl 23) or (m shl 13)
    }
    return Float.fromBits(floatBits)
  }

  private fun bfloat16ToFloat(bits: Short): Float {
    return Float.fromBits((bits.toInt() and 0xFFFF) shl 16)
  }
}
