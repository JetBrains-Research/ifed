package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class DatasetMaterializerTest {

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

    val headers = SafetensorsInspector.readHeader(outputPath)
    assertEquals(1, headers.size)
    val x = headers.first()
    assertEquals("x", x.name)
    assertEquals("F32", x.dtype)
    assertEquals(listOf(3), x.shape)

    val stats = SafetensorsInspector.readStats(outputPath).associateBy { it.name }
    assertEquals(-3.14, stats["x"]!!.min!!, 0.01)
    assertEquals(2.5, stats["x"]!!.max!!, 1e-6)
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

    val headers = SafetensorsInspector.readHeader(outputPath).associateBy { it.name }
    assertEquals("F64", headers["a"]!!.dtype)
    assertEquals(listOf(2), headers["a"]!!.shape)
    assertEquals("I32", headers["b"]!!.dtype)
    assertEquals(listOf(2), headers["b"]!!.shape)

    val stats = SafetensorsInspector.readStats(outputPath).associateBy { it.name }
    assertEquals(1.1, stats["a"]!!.min!!, 1e-9)
    assertEquals(2.2, stats["a"]!!.max!!, 1e-9)
    assertEquals(10.0, stats["b"]!!.min!!, 1e-9)
    assertEquals(20.0, stats["b"]!!.max!!, 1e-9)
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

    val headers = SafetensorsInspector.readHeader(outputPath)
    assertEquals(1, headers.size)
    assertEquals("F32", headers[0].dtype)
    assertEquals(listOf(2, 3), headers[0].shape)

    val stats = SafetensorsInspector.readStats(outputPath).first()
    assertEquals(6, stats.numElements)
    assertEquals(1.0, stats.min!!, 1e-6)
    assertEquals(6.0, stats.max!!, 1e-6)
  }

  @Test
  fun `materialize writes empty dataset`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))

    DatasetMaterializer.materialize(emptyList(), schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath)
    assertEquals(1, headers.size)
    assertEquals(listOf(0), headers[0].shape)
    assertEquals(0, SafetensorsInspector.readStats(outputPath).first().numElements)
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
  fun `materialize ignores undeclared fields from records`(@TempDir tempDir: Path) = runTest {
    val outputPath = tempDir.resolve("out.safetensors")
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32))
    val records = listOf(
      DatasetRecord(mapOf("x" to 1.0f, "a" to 10.0f, "b" to 20.0f, "c" to 30.0f, "d" to 40.0f)),
      DatasetRecord(mapOf("x" to 2.0f, "a" to 11.0f, "b" to 21.0f, "c" to 31.0f, "d" to 41.0f)),
    )

    DatasetMaterializer.materialize(records, schema, outputPath)

    val headers = SafetensorsInspector.readHeader(outputPath)
    assertEquals(1, headers.size, "only the 1 declared field should be materialized, not 5")
    assertEquals("x", headers[0].name)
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
