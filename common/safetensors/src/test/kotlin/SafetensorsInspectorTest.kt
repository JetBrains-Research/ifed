package org.jetbrains.ifed.common.safetensors

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SafetensorsInspectorTest {

  // --- Helpers ---

  private data class TensorSpec(
    val name: String,
    val dtype: String,
    val shape: List<Int>,
    val data: ByteArray,
  )

  private fun writeSafetensors(path: Path, tensors: List<TensorSpec>) {
    var offset = 0L
    val tensorEntries = tensors.joinToString(",") { tensor ->
      val start = offset
      val end = start + tensor.data.size
      offset = end
      val shapeJson = tensor.shape.joinToString(",", "[", "]")
      """"${tensor.name}":{"dtype":"${tensor.dtype}","shape":$shapeJson,"data_offsets":[$start,$end]}"""
    }
    val headerJson = "{$tensorEntries}"
    val headerBytes = headerJson.toByteArray(Charsets.UTF_8)

    val buf = ByteBuffer.allocate(8 + headerBytes.size + tensors.sumOf { it.data.size })
      .order(ByteOrder.LITTLE_ENDIAN)
    buf.putLong(headerBytes.size.toLong())
    buf.put(headerBytes)
    tensors.forEach { buf.put(it.data) }
    Files.write(path, buf.array())
  }

  private fun f32Bytes(vararg values: Float): ByteArray {
    val buf = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buf.putFloat(it) }
    return buf.array()
  }

  private fun i32Bytes(vararg values: Int): ByteArray {
    val buf = ByteBuffer.allocate(values.size * 4).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buf.putInt(it) }
    return buf.array()
  }

  // --- readHeader ---

  @Test
  fun `readHeader returns tensor metadata`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(
      path,
      listOf(
        TensorSpec("weight", "F32", listOf(3, 2), f32Bytes(1f, 2f, 3f, 4f, 5f, 6f)),
        TensorSpec("bias", "F32", listOf(3), f32Bytes(0.1f, 0.2f, 0.3f)),
      )
    )

    val headers = SafetensorsInspector.readHeader(path)

    assertEquals(2, headers.size)
    assertEquals("weight", headers[0].name)
    assertEquals("F32", headers[0].dtype)
    assertEquals(listOf(3, 2), headers[0].shape)
    assertEquals("bias", headers[1].name)
    assertEquals(listOf(3), headers[1].shape)
  }

  @Test
  fun `readHeader skips metadata key`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    val data = f32Bytes(1f, 2f)
    val headerJson = """{"__metadata__":{"v":"1"},"x":{"dtype":"F32","shape":[2],"data_offsets":[0,8]}}"""
    val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
    val buf = ByteBuffer.allocate(8 + headerBytes.size + data.size).order(ByteOrder.LITTLE_ENDIAN)
    buf.putLong(headerBytes.size.toLong())
    buf.put(headerBytes)
    buf.put(data)
    Files.write(path, buf.array())

    val headers = SafetensorsInspector.readHeader(path)
    assertEquals(1, headers.size)
    assertEquals("x", headers[0].name)
  }

  @Test
  fun `readHeader handles empty file`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("empty.safetensors")
    writeSafetensors(path, emptyList())

    val headers = SafetensorsInspector.readHeader(path)
    assertTrue(headers.isEmpty())
  }

  // --- readStats ---

  @Test
  fun `readStats computes correct statistics for F32`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    val values = floatArrayOf(1f, 2f, 3f, 4f, 5f)
    writeSafetensors(path, listOf(TensorSpec("x", "F32", listOf(5), f32Bytes(*values))))

    val stats = SafetensorsInspector.readStats(path)

    assertEquals(1, stats.size)
    val s = stats[0]
    assertEquals("x", s.name)
    assertEquals(5, s.numElements)
    assertEquals(20, s.byteSize) // 5 * 4 bytes
    assertEquals(1.0, s.min!!, 1e-6)
    assertEquals(5.0, s.max!!, 1e-6)
    assertEquals(3.0, s.mean!!, 1e-6)
    // std = sqrt(mean of squared deviations) = sqrt(2.0)
    assertEquals(sqrt(2.0), s.std!!, 1e-6)
    assertEquals(0, s.nanCount)
    assertEquals(0, s.infCount)
  }

  @Test
  fun `readStats computes correct statistics for I32`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(path, listOf(TensorSpec("idx", "I32", listOf(4), i32Bytes(10, 20, 30, 40))))

    val stats = SafetensorsInspector.readStats(path)

    val s = stats[0]
    assertEquals(10.0, s.min!!, 1e-6)
    assertEquals(40.0, s.max!!, 1e-6)
    assertEquals(25.0, s.mean!!, 1e-6)
    assertEquals(0, s.nanCount)
    assertEquals(0, s.infCount)
  }

  @Test
  fun `readStats detects NaN values`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(
      path,
      listOf(TensorSpec("x", "F32", listOf(3), f32Bytes(1f, Float.NaN, 3f)))
    )

    val stats = SafetensorsInspector.readStats(path)
    assertEquals(1, stats[0].nanCount)
    // min/max/mean computed from non-NaN values only
    assertEquals(1.0, stats[0].min!!, 1e-6)
    assertEquals(3.0, stats[0].max!!, 1e-6)
    assertEquals(2.0, stats[0].mean!!, 1e-6)
  }

  @Test
  fun `readStats detects Inf values`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(
      path,
      listOf(TensorSpec("x", "F32", listOf(4), f32Bytes(1f, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 2f)))
    )

    val stats = SafetensorsInspector.readStats(path)
    assertEquals(2, stats[0].infCount)
    assertEquals(1.0, stats[0].min!!, 1e-6)
    assertEquals(2.0, stats[0].max!!, 1e-6)
  }

  @Test
  fun `readStats handles 2D tensor`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(
      path,
      listOf(TensorSpec("w", "F32", listOf(2, 3), f32Bytes(1f, 2f, 3f, 4f, 5f, 6f)))
    )

    val stats = SafetensorsInspector.readStats(path)
    assertEquals(6, stats[0].numElements)
    assertEquals(24, stats[0].byteSize)
    assertEquals(1.0, stats[0].min!!, 1e-6)
    assertEquals(6.0, stats[0].max!!, 1e-6)
  }

  @Test
  fun `readStats handles multiple tensors`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(
      path,
      listOf(
        TensorSpec("a", "F32", listOf(2), f32Bytes(-1f, 1f)),
        TensorSpec("b", "I32", listOf(3), i32Bytes(10, 20, 30)),
      )
    )

    val stats = SafetensorsInspector.readStats(path)
    assertEquals(2, stats.size)
    assertEquals("a", stats[0].name)
    assertEquals("b", stats[1].name)
    assertEquals(-1.0, stats[0].min!!, 1e-6)
    assertEquals(10.0, stats[1].min!!, 1e-6)
  }

  @Test
  fun `readStats returns null stats for BOOL dtype`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    val boolData = byteArrayOf(1, 0, 1)
    writeSafetensors(path, listOf(TensorSpec("mask", "BOOL", listOf(3), boolData)))

    val stats = SafetensorsInspector.readStats(path)
    assertEquals(3, stats[0].numElements)
    assertNull(stats[0].min)
    assertNull(stats[0].mean)
  }

  @Test
  fun `readStats single element tensor has std zero`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "F32", listOf(1), f32Bytes(42f))))

    val stats = SafetensorsInspector.readStats(path)
    assertEquals(42.0, stats[0].mean!!, 1e-6)
    assertEquals(0.0, stats[0].std!!, 1e-6)
  }

  // --- formatStats ---

  @Test
  fun `formatStats produces structured output`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(
      path,
      listOf(
        TensorSpec("fc.weight", "F32", listOf(4, 2), f32Bytes(0.1f, -0.2f, 0.3f, -0.4f, 0.5f, -0.6f, 0.7f, -0.8f)),
        TensorSpec("fc.bias", "F32", listOf(4), f32Bytes(0.01f, 0.02f, 0.03f, 0.04f)),
      )
    )

    val stats = SafetensorsInspector.readStats(path)
    val output = SafetensorsInspector.formatStats(stats, mapOf("round" to 3))

    assertTrue(output.contains("PyTorch State: 2 tensors"))
    assertTrue(output.contains("12 parameters"))
    assertTrue(output.contains("Tensors:"))
    assertTrue(output.contains("fc.weight"))
    assertTrue(output.contains("fc.bias"))
    assertTrue(output.contains("F32"))
    assertTrue(output.contains("min="))
    assertTrue(output.contains("max="))
    assertTrue(output.contains("Metadata:"))
    assertTrue(output.contains("round: 3"))
  }

  @Test
  fun `formatStats omits metadata section when null`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "F32", listOf(2), f32Bytes(1f, 2f))))

    val stats = SafetensorsInspector.readStats(path)
    val output = SafetensorsInspector.formatStats(stats)

    assertTrue(output.contains("Tensors:"))
    assertTrue(!output.contains("Metadata:"))
  }

  @Test
  fun `formatStats omits metadata section when empty`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("test.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "F32", listOf(2), f32Bytes(1f, 2f))))

    val stats = SafetensorsInspector.readStats(path)
    val output = SafetensorsInspector.formatStats(stats, emptyMap())

    assertTrue(!output.contains("Metadata:"))
  }
}
