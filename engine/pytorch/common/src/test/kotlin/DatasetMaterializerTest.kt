package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DatasetMaterializerTest {

  private data class SafetensorsFile(
    val header: Map<String, TensorMeta>,
    val tensors: Map<String, List<Any>>,
  )

  private data class TensorMeta(
    val dtype: String,
    val shape: List<Long>,
    val dataOffsets: Pair<Long, Long>,
  )

  @Suppress("UNCHECKED_CAST")
  private fun readSafetensors(path: Path): SafetensorsFile {
    val bytes = Files.readAllBytes(path)
    val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

    val headerSize = buf.getLong()
    val headerBytes = ByteArray(headerSize.toInt())
    buf.get(headerBytes)
    val headerJson = String(headerBytes, Charsets.UTF_8)

    // Simple JSON parsing for test verification
    val parsed = parseSimpleJson(headerJson)
    val dataStart = 8 + headerSize.toInt()

    val header = mutableMapOf<String, TensorMeta>()
    val tensors = mutableMapOf<String, List<Any>>()

    for ((name, info) in parsed) {
      if (name == "__metadata__") continue
      val infoMap = info as Map<String, Any>
      val dtype = infoMap["dtype"] as String
      val shape = (infoMap["shape"] as List<Number>).map { it.toLong() }
      val offsets = (infoMap["data_offsets"] as List<Number>).map { it.toLong() }
      val meta = TensorMeta(dtype, shape, offsets[0] to offsets[1])
      header[name] = meta

      val dataBuf = ByteBuffer.wrap(bytes, dataStart + offsets[0].toInt(), (offsets[1] - offsets[0]).toInt())
        .order(ByteOrder.LITTLE_ENDIAN)
      val totalElements = shape.fold(1L) { acc, v -> acc * v }.toInt()
      val values = mutableListOf<Any>()
      repeat(totalElements) {
        when (dtype) {
          "F32" -> values.add(dataBuf.getFloat())
          "F64" -> values.add(dataBuf.getDouble())
          "I32" -> values.add(dataBuf.getInt())
          "I64" -> values.add(dataBuf.getLong())
        }
      }
      tensors[name] = values
    }

    return SafetensorsFile(header, tensors)
  }

  @Suppress("UNCHECKED_CAST")
  private fun parseSimpleJson(json: String): Map<String, Any> {
    // Use a basic approach: leverage the fact that safetensors header is simple JSON
    val result = mutableMapOf<String, Any>()
    // Strip outer braces
    val inner = json.trim().removePrefix("{").removeSuffix("}")
    // Split by top-level entries (tensor names)
    var depth = 0
    var current = StringBuilder()
    var key: String? = null
    var inString = false
    var escape = false

    for (ch in inner) {
      if (escape) { current.append(ch); escape = false; continue }
      if (ch == '\\') { current.append(ch); escape = true; continue }
      if (ch == '"') inString = !inString
      if (!inString) {
        if (ch == '{' || ch == '[') depth++
        if (ch == '}' || ch == ']') depth--
        if (ch == ':' && depth == 0 && key == null) {
          key = current.toString().trim().removeSurrounding("\"")
          current = StringBuilder()
          continue
        }
        if (ch == ',' && depth == 0 && key != null) {
          result[key!!] = parseValue(current.toString().trim())
          key = null
          current = StringBuilder()
          continue
        }
      }
      current.append(ch)
    }
    if (key != null && current.isNotEmpty()) {
      result[key!!] = parseValue(current.toString().trim())
    }
    return result
  }

  @Suppress("UNCHECKED_CAST")
  private fun parseValue(s: String): Any {
    if (s.startsWith("{")) return parseSimpleJson(s)
    if (s.startsWith("[")) {
      val inner = s.removePrefix("[").removeSuffix("]").trim()
      if (inner.isEmpty()) return emptyList<Any>()
      return inner.split(",").map { parseValue(it.trim()) }
    }
    if (s.startsWith("\"")) return s.removeSurrounding("\"")
    return s.toDoubleOrNull() ?: s
  }

  @Test
  fun `materialize writes safetensors format`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))
    val records = listOf(
      DatasetRecord(mapOf("x" to 1.0f)),
      DatasetRecord(mapOf("x" to 2.5f)),
      DatasetRecord(mapOf("x" to -3.14f)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val result = readSafetensors(outputPath)
    assertEquals(setOf("x"), result.header.keys)
    assertEquals("F32", result.header["x"]!!.dtype)
    assertEquals(listOf(3L), result.header["x"]!!.shape)

    val values = result.tensors["x"]!!
    assertEquals(3, values.size)
    assertEquals(1.0f, values[0] as Float, 1e-6f)
    assertEquals(2.5f, values[1] as Float, 1e-6f)
    assertEquals(-3.14f, values[2] as Float, 1e-6f)
  }

  @Test
  fun `materialize writes multiple fields sorted by name`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf(
      "b" to FieldDescriptor(DataType.INT32),
      "a" to FieldDescriptor(DataType.FLOAT64),
    )
    val records = listOf(
      DatasetRecord(mapOf("b" to 10, "a" to 1.1)),
      DatasetRecord(mapOf("b" to 20, "a" to 2.2)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val result = readSafetensors(outputPath)
    assertEquals("F64", result.header["a"]!!.dtype)
    assertEquals(listOf(2L), result.header["a"]!!.shape)
    assertEquals("I32", result.header["b"]!!.dtype)
    assertEquals(listOf(2L), result.header["b"]!!.shape)

    assertEquals(1.1, result.tensors["a"]!![0] as Double, 1e-9)
    assertEquals(2.2, result.tensors["a"]!![1] as Double, 1e-9)
    assertEquals(10, result.tensors["b"]!![0] as Int)
    assertEquals(20, result.tensors["b"]!![1] as Int)
  }

  @Test
  fun `materialize handles vector fields with 2D shape`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("features" to FieldDescriptor(DataType.FLOAT32, elementsPerRecord = 3))
    val records = listOf(
      DatasetRecord(mapOf("features" to listOf(1.0f, 2.0f, 3.0f))),
      DatasetRecord(mapOf("features" to listOf(4.0f, 5.0f, 6.0f))),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val result = readSafetensors(outputPath)
    assertEquals("F32", result.header["features"]!!.dtype)
    assertEquals(listOf(2L, 3L), result.header["features"]!!.shape)

    val values = result.tensors["features"]!!
    assertEquals(6, values.size)
    assertEquals(1.0f, values[0] as Float, 1e-6f)
    assertEquals(6.0f, values[5] as Float, 1e-6f)
  }

  @Test
  fun `materialize writes empty dataset`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))

    DatasetMaterializer.materialize(emptyList(), schema, outputPath)

    val result = readSafetensors(outputPath)
    assertEquals(listOf(0L), result.header["x"]!!.shape)
    assertTrue(result.tensors["x"]!!.isEmpty())
  }

  @Test
  fun `materialize returns record count`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))
    val records = (1..5).map { DatasetRecord(mapOf("x" to it.toFloat())) }

    val count = DatasetMaterializer.materialize(records, schema, outputPath)
    assertEquals(5L, count)
  }

  @Test
  fun `materialize throws on missing field`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32), "y" to FieldDescriptor(DataType.FLOAT32))
    val records = listOf(DatasetRecord(mapOf("x" to 1.0f)))

    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(records, schema, outputPath)
    }
    assertTrue(ex.message.orEmpty().contains("y"))
    assertTrue(ex.message.orEmpty().contains("missing"))
  }

  @Test
  fun `materialize throws on non-numeric value`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))
    val records = listOf(DatasetRecord(mapOf("x" to "not-a-number")))

    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(records, schema, outputPath)
    }
    assertTrue(ex.message.orEmpty().contains("numeric"))
  }

  @Test
  fun `materialize throws on empty schema`(@TempDir tempDir: Path) = runTest {
    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(emptyList(), emptyMap(), tempDir.resolve("out.safetensors"))
    }
    assertTrue(ex.message.orEmpty().contains("schema"))
  }

  @Test
  fun `materialize throws on int32 overflow`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("id" to FieldDescriptor(DataType.INT32))
    val records = listOf(DatasetRecord(mapOf("id" to 3000000000L)))

    val ex = assertFailsWith<IllegalArgumentException> {
      DatasetMaterializer.materialize(records, schema, outputPath)
    }
    assertTrue(ex.message.orEmpty().contains("overflows"))
  }

  @Test
  fun `materialize creates parent directories`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("deeply").resolve("nested").resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))

    DatasetMaterializer.materialize(emptyList(), schema, outputPath)
    assertTrue(Files.exists(outputPath))
  }

  @Test
  fun `materialize performance with large dataset`(@TempDir tempDir: Path) = runBlocking {
    val numRecords = 100_000
    val numFeatures = 10
    val schema = (0 until numFeatures).associate { "f$it" to FieldDescriptor(DataType.FLOAT32) }
    val records = List(numRecords) { r ->
      DatasetRecord((0 until numFeatures).associate { f -> "f$f" to (r * numFeatures + f).toFloat() })
    }

    // Warmup
    repeat(3) {
      DatasetMaterializer.materialize(records, schema, tempDir.resolve("warmup$it.safetensors"))
    }

    val iterations = 5
    val times = LongArray(iterations)
    for (i in 0 until iterations) {
      val path = tempDir.resolve("perf$i.safetensors")
      val start = System.nanoTime()
      DatasetMaterializer.materialize(records, schema, path)
      times[i] = System.nanoTime() - start
    }

    val medianMs = times.sorted()[iterations / 2] / 1_000_000.0
    val fileSize = Files.size(tempDir.resolve("perf${iterations - 1}.safetensors"))
    val throughputMBs = fileSize / 1_000_000.0 / (medianMs / 1_000.0)

    println("DatasetMaterializer perf: ${numRecords}x${numFeatures} FLOAT32")
    println("  median: ${"%.1f".format(medianMs)} ms")
    println("  throughput: ${"%.1f".format(throughputMBs)} MB/s")
    println("  file size: ${"%.1f".format(fileSize / 1_000_000.0)} MB")

    assertTrue(medianMs < 2000, "Materialization took ${medianMs}ms, expected < 2000ms")
  }
}
