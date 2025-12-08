package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.assertEquals

class ChronicleQueueDatasetStorageTest {
  @TempDir
  lateinit var tempDir: Path

  @Test
  fun `should write and read single record`() = runTest {
    val storage = ChronicleQueueDatasetStorage()
    val queuePath = tempDir.resolve("test-queue").toString()

    val writer = storage.openToWrite(queuePath)
    val record = DatasetRecord(mapOf("key1" to "value1", "key2" to 42))
    writer.write(record)

    val reader = storage.openToRead(queuePath)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals(mapOf("key1" to "value1", "key2" to 42), records[0].fields)
  }

  @Test
  fun `should write and read multiple records`() = runTest {
    val storage = ChronicleQueueDatasetStorage()
    val queuePath = tempDir.resolve("test-queue-multiple").toString()

    val writer = storage.openToWrite(queuePath)
    val records = listOf(
      DatasetRecord(mapOf("id" to 1, "name" to "Alice")),
      DatasetRecord(mapOf("id" to 2, "name" to "Bob")),
      DatasetRecord(mapOf("id" to 3, "name" to "Charlie"))
    )

    records.forEach { writer.write(it) }
    val reader = storage.openToRead(queuePath)
    val readRecords = reader.iterate().toList()

    assertEquals(3, readRecords.size)
    assertEquals(mapOf("id" to 1, "name" to "Alice"), readRecords[0].fields)
    assertEquals(mapOf("id" to 2, "name" to "Bob"), readRecords[1].fields)
    assertEquals(mapOf("id" to 3, "name" to "Charlie"), readRecords[2].fields)
  }

  @Test
  fun `should count records correctly`() = runTest {
    val storage = ChronicleQueueDatasetStorage()
    val queuePath = tempDir.resolve("test-queue-count").toString()

    val writer = storage.openToWrite(queuePath)
    repeat(5) { i ->
      writer.write(DatasetRecord(mapOf("index" to i)))
    }

    val reader = storage.openToRead(queuePath)
    val count = reader.count()

    assertEquals(5, count)
  }

  @Test
  fun `should handle empty queue`() = runTest {
    val storage = ChronicleQueueDatasetStorage()
    val queuePath = tempDir.resolve("test-queue-empty").toString()

    storage.openToWrite(queuePath)
    val reader = storage.openToRead(queuePath)
    val records = reader.iterate().toList()
    val count = reader.count()

    assertEquals(0, records.size)
    assertEquals(0, count)
  }

  @Test
  fun `should persist data across reader instances`() = runTest {
    val storage = ChronicleQueueDatasetStorage()
    val queuePath = tempDir.resolve("test-queue-persist").toString()

    val writer = storage.openToWrite(queuePath)
    writer.write(DatasetRecord(mapOf("test" to "persistence")))

    val reader1 = storage.openToRead(queuePath)
    val records1 = reader1.iterate().toList()
    assertEquals(1, records1.size)

    val reader2 = storage.openToRead(queuePath)
    val records2 = reader2.iterate().toList()
    assertEquals(1, records2.size)
    assertEquals(records1[0].fields, records2[0].fields)
  }

  @Test
  fun `should handle complex nested data structures`() = runTest {
    val storage = ChronicleQueueDatasetStorage()
    val queuePath = tempDir.resolve("test-queue-nested").toString()

    val writer = storage.openToWrite(queuePath)
    val complexRecord = DatasetRecord(
      mapOf(
        "simple" to "value",
        "number" to 123,
        "nested" to mapOf("inner" to "data", "count" to 42),
        "list" to listOf(1, 2, 3)
      )
    )
    writer.write(complexRecord)

    val reader = storage.openToRead(queuePath)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals("value", records[0].fields["simple"])
    assertEquals(123, records[0].fields["number"])
  }
}
