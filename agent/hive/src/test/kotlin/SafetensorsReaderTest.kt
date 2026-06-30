package org.jetbrains.ifed.agent.hive

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Helper to write minimal safetensors files for testing.
 *
 * Safetensors format:
 *   [8 bytes LE u64: header_size][JSON header bytes][tensor data bytes]
 *
 * Header JSON: {"field": {"dtype": "F32", "shape": [N], "data_offsets": [0, byteLen]}}
 */
class SafetensorsReaderTest {

  // --- Helper to write safetensors files ---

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

  private fun i64Bytes(vararg values: Long): ByteArray {
    val buf = ByteBuffer.allocate(values.size * 8).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buf.putLong(it) }
    return buf.array()
  }

  // --- recordCount ---

  @Test
  fun `recordCount returns correct count for 1D tensor`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "F32", listOf(5), f32Bytes(1f, 2f, 3f, 4f, 5f))))

    assertEquals(5, SafetensorsReader.recordCount(path))
  }

  @Test
  fun `recordCount returns correct count for 2D tensor`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("features", "F32", listOf(3, 4), f32Bytes(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f, 11f, 12f))))

    assertEquals(3, SafetensorsReader.recordCount(path))
  }

  @Test
  fun `recordCount infers from first tensor when multiple tensors present`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(
      path,
      listOf(
        TensorSpec("label", "I32", listOf(4), i32Bytes(0, 1, 2, 3)),
        TensorSpec("value", "F32", listOf(4), f32Bytes(0.1f, 0.2f, 0.3f, 0.4f)),
      )
    )

    assertEquals(4, SafetensorsReader.recordCount(path))
  }

  @Test
  fun `recordCount throws when file has no tensors`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("empty.safetensors")
    writeSafetensors(path, emptyList())

    assertThrows<IllegalArgumentException> {
      SafetensorsReader.recordCount(path)
    }
  }

  // --- readAsRecords: happy path ---

  @Test
  fun `readAsRecords reads F32 scalar tensor as list of Double records`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "F32", listOf(3), f32Bytes(1.0f, 2.5f, -3.0f))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(1.0, records[0]["x"] as Double, 1e-6)
    assertEquals(2.5, records[1]["x"] as Double, 1e-6)
    assertEquals(-3.0, records[2]["x"] as Double, 1e-6)
  }

  @Test
  fun `readAsRecords reads I32 tensor as list of Int records`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("label", "I32", listOf(3), i32Bytes(10, 20, 30))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(10, records[0]["label"] as Int)
    assertEquals(20, records[1]["label"] as Int)
    assertEquals(30, records[2]["label"] as Int)
  }

  @Test
  fun `readAsRecords reads I64 tensor as list of Long records`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("id", "I64", listOf(2), i64Bytes(100L, 200L))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(2, records.size)
    assertEquals(100L, records[0]["id"] as Long)
    assertEquals(200L, records[1]["id"] as Long)
  }

  @Test
  fun `readAsRecords handles multiple tensor fields per record`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(
      path,
      listOf(
        TensorSpec("label", "I32", listOf(3), i32Bytes(0, 1, 2)),
        TensorSpec("value", "F32", listOf(3), f32Bytes(0.5f, 1.5f, 2.5f)),
      )
    )

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(0, records[0]["label"] as Int)
    assertEquals(0.5, records[0]["value"] as Double, 1e-6)
    assertEquals(1, records[1]["label"] as Int)
    assertEquals(1.5, records[1]["value"] as Double, 1e-6)
  }

  @Test
  fun `readAsRecords handles 2D tensor as list values per row`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    // 2 rows, 3 features each
    writeSafetensors(
      path,
      listOf(TensorSpec("features", "F32", listOf(2, 3), f32Bytes(1f, 2f, 3f, 4f, 5f, 6f)))
    )

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(2, records.size)

    @Suppress("UNCHECKED_CAST")
    val row0Features = records[0]["features"] as List<Double>
    assertEquals(3, row0Features.size)
    assertEquals(1.0, row0Features[0], 1e-6)
    assertEquals(2.0, row0Features[1], 1e-6)
    assertEquals(3.0, row0Features[2], 1e-6)

    @Suppress("UNCHECKED_CAST")
    val row1Features = records[1]["features"] as List<Double>
    assertEquals(3, row1Features.size)
    assertEquals(4.0, row1Features[0], 1e-6)
    assertEquals(5.0, row1Features[1], 1e-6)
    assertEquals(6.0, row1Features[2], 1e-6)
  }

  @Test
  fun `readAsRecords returns empty sequence for file with no tensors`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("empty.safetensors")
    writeSafetensors(path, emptyList())

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertTrue(records.isEmpty())
  }

  @Test
  fun `readAsRecords skips __metadata__ key`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    // Write header manually with a __metadata__ key
    val tensorData = f32Bytes(1.0f, 2.0f)
    val headerJson = """{"__metadata__":{"custom":"value"},"x":{"dtype":"F32","shape":[2],"data_offsets":[0,8]}}"""
    val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
    val buf = ByteBuffer.allocate(8 + headerBytes.size + tensorData.size).order(ByteOrder.LITTLE_ENDIAN)
    buf.putLong(headerBytes.size.toLong())
    buf.put(headerBytes)
    buf.put(tensorData)
    Files.write(path, buf.array())

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(2, records.size)
    assertTrue(records[0].containsKey("x"))
    assertTrue(!records[0].containsKey("__metadata__"))
  }

  // --- inferSchema dtype mapping ---

  @Test
  fun `inferSchema F32 produces float32 short type`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "F32", listOf(3), f32Bytes(1f, 2f, 3f))))
    assertEquals(mapOf("x" to "float32"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema F64 produces float64 short type`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    val buf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN); buf.putDouble(1.0); buf.flip()
    writeSafetensors(path, listOf(TensorSpec("x", "F64", listOf(1), buf.array())))
    assertEquals(mapOf("x" to "float64"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema I32 produces int32 short type`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "I32", listOf(2), i32Bytes(1, 2))))
    assertEquals(mapOf("x" to "int32"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema I64 produces int64 short type`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "I64", listOf(2), i64Bytes(1L, 2L))))
    assertEquals(mapOf("x" to "int64"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema F16 produces float16 not float64`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "F16", listOf(2), f16Bytes(1.0f, 2.0f))))
    assertEquals(mapOf("x" to "float16"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema BF16 produces bfloat16 not float64`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "BF16", listOf(2), bf16Bytes(1.0f, 2.0f))))
    assertEquals(mapOf("x" to "bfloat16"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema I16 produces int16 not int32`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "I16", listOf(2), i16Bytes(1, 2))))
    assertEquals(mapOf("x" to "int16"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema I8 produces int8 not int32`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "I8", listOf(2), i8Bytes(1, 2))))
    assertEquals(mapOf("x" to "int8"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema U8 produces uint8 not int32`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "U8", listOf(2), u8Bytes(0, 255))))
    assertEquals(mapOf("x" to "uint8"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema BOOL produces bool`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "BOOL", listOf(2), boolBytes(true, false))))
    assertEquals(mapOf("x" to "bool"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema 2D tensor encodes trailing dims in brackets`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("img", "F32", listOf(4, 3), f32Bytes(1f, 2f, 3f, 4f, 5f, 6f, 7f, 8f, 9f, 10f, 11f, 12f))))
    assertEquals(mapOf("img" to "float32[3]"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema 3D tensor encodes two trailing dims`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    val size = 2 * 3 * 4
    val data = f32Bytes(*FloatArray(size) { it.toFloat() })
    writeSafetensors(path, listOf(TensorSpec("img", "F32", listOf(2, 3, 4), data)))
    assertEquals(mapOf("img" to "float32[3,4]"), SafetensorsReader.inferSchema(path))
  }

  @Test
  fun `inferSchema multiple fields produces all fields`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(
      path,
      listOf(
        TensorSpec("label", "I32", listOf(3), i32Bytes(0, 1, 2)),
        TensorSpec("value", "F32", listOf(3), f32Bytes(0.1f, 0.2f, 0.3f)),
      )
    )
    val schema = SafetensorsReader.inferSchema(path)
    assertEquals("int32", schema["label"])
    assertEquals("float32", schema["value"])
  }

  @Test
  fun `inferSchema throws when file has no tensors`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("empty.safetensors")
    writeSafetensors(path, emptyList())
    assertThrows<IllegalArgumentException> { SafetensorsReader.inferSchema(path) }
  }

  // --- Exotic dtypes ---

  private fun f16Bytes(vararg values: Float): ByteArray {
    val buf = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buf.putShort(floatToHalf(it)) }
    return buf.array()
  }

  private fun floatToHalf(f: Float): Short {
    val bits = f.toBits()
    val s = (bits ushr 16) and 0x8000
    val e = ((bits ushr 23) and 0xFF) - 127 + 15
    val m = bits and 0x7FFFFF
    return when {
      e <= 0 -> s.toShort() // flush to zero for simplicity
      e >= 31 -> (s or 0x7C00).toShort() // infinity
      else -> (s or (e shl 10) or (m ushr 13)).toShort()
    }
  }

  private fun bf16Bytes(vararg values: Float): ByteArray {
    val buf = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buf.putShort((it.toBits() ushr 16).toShort()) }
    return buf.array()
  }

  private fun i16Bytes(vararg values: Short): ByteArray {
    val buf = ByteBuffer.allocate(values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
    values.forEach { buf.putShort(it) }
    return buf.array()
  }

  private fun i8Bytes(vararg values: Byte): ByteArray = values

  private fun u8Bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

  private fun boolBytes(vararg values: Boolean): ByteArray = ByteArray(values.size) { if (values[it]) 1 else 0 }

  @Test
  fun `readAsRecords reads F16 tensor as Double`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "F16", listOf(3), f16Bytes(1.0f, 2.0f, 0.5f))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(1.0, records[0]["x"] as Double, 1e-2)
    assertEquals(2.0, records[1]["x"] as Double, 1e-2)
    assertEquals(0.5, records[2]["x"] as Double, 1e-2)
  }

  @Test
  fun `readAsRecords reads BF16 tensor as Double`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "BF16", listOf(3), bf16Bytes(1.0f, -3.0f, 0.25f))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(1.0, records[0]["x"] as Double, 1e-2)
    assertEquals(-3.0, records[1]["x"] as Double, 1e-2)
    assertEquals(0.25, records[2]["x"] as Double, 1e-2)
  }

  @Test
  fun `readAsRecords reads I16 tensor as Int`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "I16", listOf(3), i16Bytes(100, -200, 32767))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(100, records[0]["x"] as Int)
    assertEquals(-200, records[1]["x"] as Int)
    assertEquals(32767, records[2]["x"] as Int)
  }

  @Test
  fun `readAsRecords reads I8 tensor as Int`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "I8", listOf(3), i8Bytes(1, -1, 127))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(1, records[0]["x"] as Int)
    assertEquals(-1, records[1]["x"] as Int)
    assertEquals(127, records[2]["x"] as Int)
  }

  @Test
  fun `readAsRecords reads U8 tensor as Int`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "U8", listOf(3), u8Bytes(0, 128, 255))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(0, records[0]["x"] as Int)
    assertEquals(128, records[1]["x"] as Int)
    assertEquals(255, records[2]["x"] as Int)
  }

  @Test
  fun `readAsRecords reads BOOL tensor as Boolean`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    writeSafetensors(path, listOf(TensorSpec("x", "BOOL", listOf(3), boolBytes(true, false, true))))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(3, records.size)
    assertEquals(true, records[0]["x"] as Boolean)
    assertEquals(false, records[1]["x"] as Boolean)
    assertEquals(true, records[2]["x"] as Boolean)
  }

  @Test
  fun `readAsRecords reads F16 negative zero and subnormal`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("data.safetensors")
    // negative zero = 0x8000, smallest subnormal = 0x0001
    val data = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
      .putShort(0x8000.toShort()) // -0.0
      .putShort(0x0001.toShort()) // smallest subnormal ~5.96e-8
      .array()
    writeSafetensors(path, listOf(TensorSpec("x", "F16", listOf(2), data)))

    val records = SafetensorsReader.readAsRecords(path).toList()

    assertEquals(2, records.size)
    assertEquals(-0.0, records[0]["x"] as Double, 0.0)
    assertTrue((records[1]["x"] as Double) > 0.0 && (records[1]["x"] as Double) < 1e-4)
  }

  // --- Error scenarios ---

  @Test
  fun `readAsRecords throws on inconsistent row counts across tensors`(@TempDir tempDir: Path) {
    val path = tempDir.resolve("bad.safetensors")
    // Manually write a header with inconsistent shapes; bypass writeSafetensors to produce bad data
    val data1 = f32Bytes(1f, 2f)    // 2 rows
    val data2 = f32Bytes(1f, 2f, 3f) // 3 rows - inconsistent
    val headerJson = """{"a":{"dtype":"F32","shape":[2],"data_offsets":[0,8]},"b":{"dtype":"F32","shape":[3],"data_offsets":[8,20]}}"""
    val headerBytes = headerJson.toByteArray(Charsets.UTF_8)
    val buf = ByteBuffer.allocate(8 + headerBytes.size + data1.size + data2.size).order(ByteOrder.LITTLE_ENDIAN)
    buf.putLong(headerBytes.size.toLong())
    buf.put(headerBytes)
    buf.put(data1)
    buf.put(data2)
    Files.write(path, buf.array())

    val ex = assertThrows<IllegalArgumentException> {
      SafetensorsReader.readAsRecords(path).toList()
    }

    assertTrue(ex.message.orEmpty().isNotEmpty())
  }
}
