package org.jetbrains.ifed.engine.pytorch.common

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.safetensors.SafetensorsInspector
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.*

class DatasetMaterializationBudgetTest {
  private val scalar = mapOf("x" to FieldDescriptor(DataType.FLOAT32))
  private val mib = 1024L * 1024

  private fun reader(count: Long, records: Sequence<DatasetRecord>) = object : DatasetReader {
    override suspend fun count() = count
    override suspend fun iterate() = records
    override fun close() {}
  }

  @Test
  fun `invalid dimensions fail before iteration or allocation`(@TempDir dir: Path) = runTest {
    val neverRead = sequence<DatasetRecord> { error("Must reject before reading data") }
    for ((count, width) in listOf(-1L to 1, Long.MAX_VALUE to 1, 2L to Int.MAX_VALUE)) {
      val error = assertFailsWith<DatasetSizeLimitException> {
        DatasetMaterializer.materialize(
          reader(count, neverRead), mapOf("private_field" to FieldDescriptor(DataType.FLOAT32, width)),
          dir.resolve("out"), Long.MAX_VALUE,
        )
      }
      assertEquals("DATASET_SIZE_LIMIT: Dataset dimensions exceed supported array sizes.", error.message)
    }
    assertFalse(Files.exists(dir.resolve("out")))
  }

  @Test
  fun `initial budget includes dense column masks and preserves existing output`(@TempDir dir: Path) = runTest {
    val out = dir.resolve("out")
    Files.writeString(out, "previous result")
    val neverRead = sequence<DatasetRecord> { error("Must reject before reading data") }
    assertFailsWith<MaterializationLimitException> {
      DatasetMaterializer.materialize(reader(200_000, neverRead), scalar, out, 1_900_000)
    }
    assertEquals("previous result", Files.readString(out))
    assertFalse(Files.exists(dir.resolve("out.tmp")))
  }

  @Test
  fun `growth rejects old and new allocation peak even when final arrays fit`(@TempDir dir: Path) = runTest {
    val schema = mapOf("x" to FieldDescriptor(DataType.FLOAT32, 16))
    val record = DatasetRecord(mapOf("x" to List(16) { 1.0f }))
    val records = List(10_001) { record }.asSequence()
    DatasetMaterializer.materialize(reader(20_000, records), schema, dir.resolve("fits"), 2_500_000)
    assertFailsWith<MaterializationLimitException> {
      DatasetMaterializer.materialize(reader(10_000, records), schema, dir.resolve("growth"), 2_500_000)
    }
    assertFalse(Files.exists(dir.resolve("growth")))
  }

  @Test
  fun `inaccurate counts keep identical numeric string and mask output`(@TempDir dir: Path) = runTest {
    val schema = DataType.entries.associate { it.name to FieldDescriptor(it) }
    val values = DataType.entries.associate { it.name to if (it == DataType.STRING) "value" else 1 }
    val records = List(25) { if (it % 3 == 0) DatasetRecord(emptyMap()) else DatasetRecord(values) }
    val exact = dir.resolve("exact")
    DatasetMaterializer.materialize(records, schema, exact, 2 * mib)
    for (estimate in listOf(0L, 1L, 100L)) {
      val out = dir.resolve("estimate-$estimate")
      assertEquals(25L, DatasetMaterializer.materialize(reader(estimate, records.asSequence()), schema, out, 2 * mib))
      assertContentEquals(Files.readAllBytes(exact), Files.readAllBytes(out))
    }
  }

  @Test
  fun `retained strings and encoding scratch are bounded separately`(@TempDir dir: Path) = runTest {
    val schema = mapOf("private_field" to FieldDescriptor(DataType.STRING))
    for (length in listOf(600_000, 200_000)) {
      val records = listOf(DatasetRecord(mapOf("private_field" to "s".repeat(length))))
      val error = assertFailsWith<MaterializationLimitException> {
        DatasetMaterializer.materialize(records, schema, dir.resolve("out"), 2 * mib)
      }
      assertEquals("DATASET_MEMORY_LIMIT: Dataset preparation exceeds its configured memory budget.", error.message)
      assertFalse(Files.exists(dir.resolve("out.tmp")))
    }
    DatasetMaterializer.materialize(
      listOf(DatasetRecord(mapOf("private_field" to "s".repeat(100_000)))), schema, dir.resolve("fits"), 2 * mib,
    )
  }

  @Test
  fun `streamed UTF8 offsets match encoding including malformed surrogates`(@TempDir dir: Path) = runTest {
    val values = listOf("", "ascii", "é", "漢字", "\uD83D\uDE00", "\uD800x", "\uDC00", "\uD800\uD800")
    val out = dir.resolve("strings")
    DatasetMaterializer.materialize(
      values.map { DatasetRecord(mapOf("s" to it)) }, mapOf("s" to FieldDescriptor(DataType.STRING)), out, 2 * mib,
    )
    val bytes = Files.readAllBytes(out)
    val tensors = SafetensorsInspector.readHeader(out).associateBy { it.name }
    val data = tensors.getValue("s.__data__")
    val offsets = tensors.getValue("s.__offsets__")
    val encoded = values.map { it.toByteArray(Charsets.UTF_8) }
    assertContentEquals(encoded.flatMap { it.toList() }.toByteArray(), bytes.copyOfRange(data.dataStart.toInt(), data.dataEnd.toInt()))
    val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    buffer.position(offsets.dataStart.toInt())
    var offset = 0L
    assertEquals(offset, buffer.long)
    for (value in encoded) {
      offset += value.size
      assertEquals(offset, buffer.long)
    }
  }

  @Test
  fun `size arithmetic rejects overflow without allocating`() {
    assertFailsWith<DatasetSizeLimitException> { checkedSizeAdd(Long.MAX_VALUE, 1) }
    assertFailsWith<DatasetSizeLimitException> { checkedSizeMultiply(Long.MAX_VALUE, 2) }
    val memory = MaterializationMemory(scalar, Long.MAX_VALUE)
    assertFailsWith<DatasetSizeLimitException> { memory.checkEncoding(Int.MAX_VALUE) }
    for (shape in listOf(listOf(65536, 65537), listOf(-2, -2), listOf(0), listOf(Int.MAX_VALUE))) {
      assertFailsWith<DatasetSizeLimitException> { FieldJson(dims = shape).toFieldDescriptor() }
    }
    assertEquals(6, FieldJson(dims = listOf(2, 3)).toFieldDescriptor().elementsPerRecord)
  }
}
