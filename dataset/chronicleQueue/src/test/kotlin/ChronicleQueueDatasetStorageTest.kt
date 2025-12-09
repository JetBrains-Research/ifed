package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetReference
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertEquals

class ChronicleQueueDatasetStorageTest {
  @TempDir
  lateinit var tempDir: Path

  @Test
  fun `should write and read single record`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue")

    val writer = storage.openToWrite(dataset, RetentionPolicy())
    val record = DatasetRecord(mapOf("key1" to "value1", "key2" to 42))
    writer.write(record)

    val reader = storage.openToRead(dataset)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals(mapOf("key1" to "value1", "key2" to 42), records[0].fields)
  }

  @Test
  fun `should write and read multiple records`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue-multiple")

    val writer = storage.openToWrite(dataset, RetentionPolicy())
    val records = listOf(
      DatasetRecord(mapOf("id" to 1, "name" to "Alice")),
      DatasetRecord(mapOf("id" to 2, "name" to "Bob")),
      DatasetRecord(mapOf("id" to 3, "name" to "Charlie"))
    )

    records.forEach { writer.write(it) }
    val reader = storage.openToRead(dataset)
    val readRecords = reader.iterate().toList()

    assertEquals(3, readRecords.size)
    assertEquals(mapOf("id" to 1, "name" to "Alice"), readRecords[0].fields)
    assertEquals(mapOf("id" to 2, "name" to "Bob"), readRecords[1].fields)
    assertEquals(mapOf("id" to 3, "name" to "Charlie"), readRecords[2].fields)
  }

  @Test
  fun `should count records correctly`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue-count")

    val writer = storage.openToWrite(dataset, RetentionPolicy())
    repeat(5) { i ->
      writer.write(DatasetRecord(mapOf("index" to i)))
    }

    val reader = storage.openToRead(dataset)
    val count = reader.count()
    val count1 = reader.count()

    assertEquals(5, count)
    assertEquals(5, count1)
  }

  @Test
  fun `should handle empty queue`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue-empty")

    storage.openToWrite(dataset, RetentionPolicy())
    val reader = storage.openToRead(dataset)
    val records = reader.iterate().toList()
    val count = reader.count()

    assertEquals(0, records.size)
    assertEquals(0, count)
  }

  @Test
  fun `should persist data across reader instances`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue-persist")

    val writer = storage.openToWrite(dataset, RetentionPolicy())
    writer.write(DatasetRecord(mapOf("test" to "persistence")))

    val reader1 = storage.openToRead(dataset)
    val records1 = reader1.iterate().toList()
    assertEquals(1, records1.size)

    val reader2 = storage.openToRead(dataset)
    val records2 = reader2.iterate().toList()
    assertEquals(1, records2.size)
    assertEquals(records1[0].fields, records2[0].fields)
  }

  @Test
  fun `should handle complex nested data structures`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue-nested")

    val writer = storage.openToWrite(dataset, RetentionPolicy())
    val complexRecord = DatasetRecord(
      mapOf(
        "simple" to "value",
        "number" to 123,
        "nested" to mapOf("inner" to "data", "count" to 42),
        "list" to listOf(1, 2, 3)
      )
    )
    writer.write(complexRecord)

    val reader = storage.openToRead(dataset)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals("value", records[0].fields["simple"])
    assertEquals(123, records[0].fields["number"])
  }

  @Test
  fun `should handle null values in fields`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue-null")

    val writer = storage.openToWrite(dataset, RetentionPolicy())
    val record = DatasetRecord(
      mapOf(
        "name" to "Alice",
        "age" to 30,
        "address" to null
      )
    )
    writer.write(record)

    val reader = storage.openToRead(dataset)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals("Alice", records[0].fields["name"])
    assertEquals(30, records[0].fields["age"])
    assertEquals(null, records[0].fields["address"])
  }

  @Test
  fun `should handle null values in nested structures`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue-null-nested")

    val writer = storage.openToWrite(dataset, RetentionPolicy())
    val record = DatasetRecord(
      mapOf(
        "user" to mapOf("name" to "Bob", "email" to null),
        "tags" to listOf("kotlin", null, "testing"),
        "metadata" to null
      )
    )
    writer.write(record)

    val reader = storage.openToRead(dataset)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    val userMap = records[0].fields["user"] as Map<*, *>
    assertEquals("Bob", userMap["name"])
    assertEquals(null, userMap["email"])

    val tagsList = records[0].fields["tags"] as List<*>
    assertEquals(3, tagsList.size)
    assertEquals("kotlin", tagsList[0])
    assertEquals(null, tagsList[1])
    assertEquals("testing", tagsList[2])

    assertEquals(null, records[0].fields["metadata"])
  }

  @Test
  fun `should handle all null fields`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val dataset = DatasetReference("test-app", "test-queue-all-null")

    val writer = storage.openToWrite(dataset, RetentionPolicy())
    val record = DatasetRecord(
      mapOf(
        "field1" to null,
        "field2" to null,
        "field3" to null
      )
    )
    writer.write(record)

    val reader = storage.openToRead(dataset)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals(null, records[0].fields["field1"])
    assertEquals(null, records[0].fields["field2"])
    assertEquals(null, records[0].fields["field3"])
  }

  @Test
  fun `should apply size-based retention`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir, retentionFrequency = 2))
    val dataset = DatasetReference("test-app", "test-queue-size-retention")
    val retentionPolicy = RetentionPolicy(maxSizeBytes = 1)
    val writer = storage.openToWrite(dataset, retentionPolicy)
    writer.write(DatasetRecord(mapOf("data" to "first")))
    Thread.sleep(1000) // roll cycle close timeout
    writer.write(DatasetRecord(mapOf("data" to "second")))

    val reader = storage.openToRead(dataset)
    val data = reader.iterate().toList()
    assertEquals(1, data.size)
    assertEquals("second", data[0].fields["data"])
  }

  @Test
  fun `should apply time-based retention`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir, retentionFrequency = 2))
    val dataset = DatasetReference("test-app", "test-queue-time-retention")
    val retentionPolicy = RetentionPolicy(maxAge = Duration.ofSeconds(1))
    val writer = storage.openToWrite(dataset, retentionPolicy)
    writer.write(DatasetRecord(mapOf("data" to "first")))
    Thread.sleep(1000) // roll cycle close timeout
    writer.write(DatasetRecord(mapOf("data" to "second")))

    val reader = storage.openToRead(dataset)
    val data = reader.iterate().toList()
    assertEquals(1, data.size)
    assertEquals("second", data[0].fields["data"])
  }

  @Test
  fun `should not apply retention when no policy is set`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir, retentionFrequency = 2))
    val dataset = DatasetReference("test-app", "test-queue-no-retention")
    val retentionPolicy = RetentionPolicy()
    val writer = storage.openToWrite(dataset, retentionPolicy)
    writer.write(DatasetRecord(mapOf("data" to "first")))
    Thread.sleep(1000) // roll cycle close timeout
    writer.write(DatasetRecord(mapOf("data" to "second")))

    val reader = storage.openToRead(dataset)
    val data = reader.iterate().toList()
    assertEquals(2, data.size)
    assertEquals(listOf("first", "second"), data.map { it.fields["data"] })
  }
}
