package org.jetbrains.ifed.dataset.common

import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import org.jetbrains.ifed.dataset.api.*
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.hours
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

@Dataset(name = "TestRecords")
data class TestRecord(
  val count: Int,
  val label: String,
)

@Dataset(name = "RetentionRecords", maxSizeBytes = 1024, maxAgeHours = 2)
data class RetentionRecord(
  val value: Double,
)

data class NotAnnotated(val x: Int)

class TypedDatasetWriterTest {
  private fun mockStorage(): Pair<DatasetStorage, DatasetWriter> {
    val delegate = mockk<DatasetWriter>(relaxed = true)
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } returns delegate
    return storage to delegate
  }

  @Test
  fun `returns correct version`() {
    val (storage, _) = mockStorage()
    val writer = TypedDatasetWriterImpl(TestRecord::class, storage, RetentionPolicy())

    val expected = DatasetIdentity.of(TestRecord::class).version
    assertEquals(expected, writer.version)
  }

  @Test
  fun `writes record fields to delegate`() = runTest {
    val written = mutableListOf<Map<String, Any?>>()
    val delegate = object : DatasetWriter {
      override suspend fun write(record: DatasetRecord) {
        written.add(HashMap(record.fields))
      }

      override fun close() {}
    }
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } returns delegate

    val writer = TypedDatasetWriterImpl(TestRecord::class, storage, RetentionPolicy())
    writer.write(TestRecord(count = 1, label = "first"))

    assertEquals(1, written.size)
    assertEquals(1, written[0]["count"])
    assertEquals("first", written[0]["label"])
  }

  @Test
  fun `two writers for same class have same version`() {
    val (storage, _) = mockStorage()

    val writer1 = TypedDatasetWriterImpl(TestRecord::class, storage, RetentionPolicy())
    val writer2 = TypedDatasetWriterImpl(TestRecord::class, storage, RetentionPolicy())

    assertEquals(writer1.version, writer2.version)
  }

  @Test
  fun `throws for class without @Dataset annotation`() {
    val (storage, _) = mockStorage()

    assertFailsWith<IllegalStateException> {
      TypedDatasetWriterImpl(NotAnnotated::class, storage, RetentionPolicy())
    }
  }

  @Test
  fun `resolves retention from annotation`() {
    val storage = mockk<DatasetStorage>(relaxed = true)
    val metadataSlot = slot<DatasetMetadata>()
    every { storage.openToWrite(capture(metadataSlot)) } returns mockk(relaxed = true)

    TypedDatasetWriterImpl(RetentionRecord::class, storage, RetentionPolicy())

    assertEquals(1024L, metadataSlot.captured.retention.maxSizeBytes)
    assertEquals(2.hours, metadataSlot.captured.retention.maxAge)
  }

  @Test
  fun `uses global retention when annotation has sentinel values`() {
    val storage = mockk<DatasetStorage>(relaxed = true)
    val metadataSlot = slot<DatasetMetadata>()
    every { storage.openToWrite(capture(metadataSlot)) } returns mockk(relaxed = true)

    val globalRetention = RetentionPolicy(maxSizeBytes = 999, maxAge = 10.hours)
    TypedDatasetWriterImpl(TestRecord::class, storage, globalRetention)

    assertEquals(999L, metadataSlot.captured.retention.maxSizeBytes)
    assertEquals(10.hours, metadataSlot.captured.retention.maxAge)
  }

  @Test
  fun `default RetentionPolicy produces null limits when annotation has sentinel values`() {
    val storage = mockk<DatasetStorage>(relaxed = true)
    val metadataSlot = slot<DatasetMetadata>()
    every { storage.openToWrite(capture(metadataSlot)) } returns mockk(relaxed = true)

    TypedDatasetWriterImpl(TestRecord::class, storage, RetentionPolicy())

    assertEquals(null, metadataSlot.captured.retention.maxSizeBytes)
    assertEquals(null, metadataSlot.captured.retention.maxAge)
  }

  @Test
  fun `zero maxSizeBytes in global policy is used as size cap overriding sentinel annotation`() {
    val storage = mockk<DatasetStorage>(relaxed = true)
    val metadataSlot = slot<DatasetMetadata>()
    every { storage.openToWrite(capture(metadataSlot)) } returns mockk(relaxed = true)

    TypedDatasetWriterImpl(TestRecord::class, storage, RetentionPolicy(maxSizeBytes = 0))

    assertEquals(0L, metadataSlot.captured.retention.maxSizeBytes)
  }
  @Test
  fun `concurrent writes each persist their own record`() = runTest {
    val written = mutableListOf<Map<String, Any?>>()
    val delegate = object : DatasetWriter {
      override suspend fun write(record: DatasetRecord) {
        // a real delegate suspends before serialising, which is where a shared buffer gets overwritten
        yield()
        written.add(LinkedHashMap(record.fields))
      }

      override fun close() {}
    }
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } returns delegate
    val writer = TypedDatasetWriterImpl(TestRecord::class, storage, RetentionPolicy())

    coroutineScope {
      repeat(50) { i -> launch { writer.write(TestRecord(count = i, label = "row-$i")) } }
    }

    assertEquals(50, written.size)
    // every record must be internally consistent: its label must match its own count
    for (record in written) {
      assertEquals("row-${record["count"]}", record["label"])
    }
  }

  @Test
  fun `write after close throws from the writer`() = runTest {
    val (storage, _) = mockStorage()
    val writer = TypedDatasetWriterImpl(TestRecord::class, storage, RetentionPolicy())
    writer.close()

    val ex = assertFailsWith<IllegalStateException> { writer.write(TestRecord(count = 1, label = "x")) }

    assertTrue(ex.message.orEmpty().contains("is closed"))
  }

}
