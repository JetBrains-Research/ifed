package org.jetbrains.ifed.common.safetensors

import com.fasterxml.jackson.databind.ObjectMapper
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption

data class TensorHeader(
  val name: String,
  val dtype: String,
  val shape: List<Int>,
  val dataStart: Long,
  val dataEnd: Long,
)

data class TensorStats(
  val name: String,
  val dtype: String,
  val shape: List<Int>,
  val numElements: Long,
  val byteSize: Long,
  val min: Double?,
  val max: Double?,
  val mean: Double?,
  val std: Double?,
  val nanCount: Int,
  val infCount: Int,
)

object SafetensorsInspector {

  private const val MAX_HEADER_SIZE = 100_000_000L

  private val objectMapper = ObjectMapper()

  fun bytesPerElement(dtype: String): Int = when (dtype) {
    "F32", "I32" -> 4
    "F64", "I64" -> 8
    "F16", "BF16", "I16" -> 2
    "I8", "U8", "BOOL" -> 1
    else -> error("Unsupported safetensors dtype: $dtype")
  }

  fun readHeader(path: Path): List<TensorHeader> {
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

      val root = objectMapper.readTree(headerJson)
      val dataOffset = 8 + headerSize
      val tensors = mutableListOf<TensorHeader>()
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
        tensors.add(TensorHeader(name, dtype, shape, dataOffset + start, dataOffset + end))
      }
      return tensors
    }
  }

  fun readMetadata(path: Path): Map<String, String> {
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

      val root = objectMapper.readTree(String(headerBuffer.array(), Charsets.UTF_8))
      val meta = root.get("__metadata__") ?: return emptyMap()
      val result = LinkedHashMap<String, String>()
      val names = meta.fieldNames()
      while (names.hasNext()) {
        val k = names.next()
        result[k] = meta.get(k).asText()
      }
      return result
    }
  }

  fun readStats(path: Path): List<TensorStats> {
    val headers = readHeader(path)
    if (headers.isEmpty()) return emptyList()

    return FileChannel.open(path, StandardOpenOption.READ).use { channel ->
      headers.map { header ->
        val byteSize = header.dataEnd - header.dataStart
        val numElements = if (header.shape.isEmpty()) 0L
        else header.shape.fold(1L) { acc, v -> acc * v }

        if (numElements == 0L || !isNumericDtype(header.dtype)) {
          return@map TensorStats(
            name = header.name, dtype = header.dtype, shape = header.shape,
            numElements = numElements, byteSize = byteSize,
            min = null, max = null, mean = null, std = null,
            nanCount = 0, infCount = 0,
          )
        }

        val buffer = ByteBuffer.allocate(byteSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        channel.position(header.dataStart)
        channel.read(buffer)
        buffer.flip()

        computeStats(header, buffer, numElements, byteSize)
      }
    }
  }

  fun formatStats(stats: List<TensorStats>, metadata: Map<String, Any?>? = null): String {
    val totalParams = stats.sumOf { it.numElements }
    val totalBytes = stats.sumOf { it.byteSize }
    val sb = StringBuilder()
    sb.appendLine("PyTorch State: ${stats.size} tensors, ${formatNumber(totalParams)} parameters, ${formatBytes(totalBytes)}")
    sb.appendLine()
    sb.appendLine("Tensors:")
    val maxName = stats.maxOfOrNull { it.name.length } ?: 0
    for (t in stats) {
      val shapeStr = t.shape.joinToString(", ", "[", "]")
      val line = StringBuilder()
      line.append("  ${t.name.padEnd(maxName)}  ${t.dtype.padEnd(4)}  ${shapeStr.padEnd(14)}  ${formatNumber(t.numElements).padStart(8)} params")
      if (t.min != null) {
        line.append("   min=${fmtVal(t.min)}  max=${fmtVal(t.max!!)}  mean=${fmtVal(t.mean!!)}  std=${fmtVal(t.std!!)}")
      }
      if (t.nanCount > 0) line.append("  NaN=${t.nanCount}")
      if (t.infCount > 0) line.append("  Inf=${t.infCount}")
      sb.appendLine(line)
    }
    if (metadata != null && metadata.isNotEmpty()) {
      sb.appendLine()
      sb.appendLine("Metadata:")
      for ((k, v) in metadata) {
        sb.appendLine("  $k: $v")
      }
    }
    return sb.toString().trimEnd()
  }

  private fun isNumericDtype(dtype: String): Boolean = dtype in setOf(
    "F32", "F64", "F16", "BF16", "I32", "I64", "I16", "I8", "U8",
  )

  private fun computeStats(
    header: TensorHeader,
    buffer: ByteBuffer,
    numElements: Long,
    byteSize: Long,
  ): TensorStats {
    var min = Double.MAX_VALUE
    var max = -Double.MAX_VALUE
    var nanCount = 0
    var infCount = 0
    // Welford's online algorithm
    var mean = 0.0
    var m2 = 0.0
    var count = 0L

    for (i in 0 until numElements) {
      val value = readDouble(buffer, header.dtype)
      if (value.isNaN()) { nanCount++; continue }
      if (value.isInfinite()) { infCount++; continue }
      if (value < min) min = value
      if (value > max) max = value
      count++
      val delta = value - mean
      mean += delta / count
      val delta2 = value - mean
      m2 += delta * delta2
    }

    val finalMean = if (count > 0) mean else null
    val finalStd = if (count > 1) kotlin.math.sqrt(m2 / count) else if (count == 1L) 0.0 else null
    val finalMin = if (count > 0) min else null
    val finalMax = if (count > 0) max else null

    return TensorStats(
      name = header.name, dtype = header.dtype, shape = header.shape,
      numElements = numElements, byteSize = byteSize,
      min = finalMin, max = finalMax, mean = finalMean, std = finalStd,
      nanCount = nanCount, infCount = infCount,
    )
  }

  private fun readDouble(buffer: ByteBuffer, dtype: String): Double = when (dtype) {
    "F32" -> buffer.float.toDouble()
    "F64" -> buffer.double
    "I32" -> buffer.int.toDouble()
    "I64" -> buffer.long.toDouble()
    "I16" -> buffer.short.toDouble()
    "I8" -> buffer.get().toDouble()
    "U8" -> (buffer.get().toInt() and 0xFF).toDouble()
    "F16" -> halfToFloat(buffer.short).toDouble()
    "BF16" -> bfloat16ToFloat(buffer.short).toDouble()
    else -> error("Unsupported dtype: $dtype")
  }

  fun halfToFloat(bits: Short): Float {
    val h = bits.toInt() and 0xFFFF
    val s = (h ushr 15) and 1
    val e = (h ushr 10) and 0x1F
    val m = h and 0x3FF
    val floatBits = when {
      e == 0 -> if (m == 0) s shl 31 else {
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

  fun bfloat16ToFloat(bits: Short): Float {
    return Float.fromBits((bits.toInt() and 0xFFFF) shl 16)
  }

  private fun fmtVal(v: Double): String = "%.4f".format(v)

  private fun formatNumber(n: Long): String {
    if (n < 1_000) return n.toString()
    if (n < 1_000_000) return "%,.0f".format(n.toDouble())
    return "%,.0f".format(n.toDouble())
  }

  private fun formatBytes(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024 * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
    else -> "%.1f GB".format(bytes / (1024.0 * 1024 * 1024))
  }
}
