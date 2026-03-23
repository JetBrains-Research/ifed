package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class ChronicleQueueDatasetStorageTest {
  @TempDir
  lateinit var tempDir: Path

  private val testMeta = DatasetIdentity(
    name = "test-queue",
    version = "1.0",
  )

  @Test
  fun `should write and read single record`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))

    val writer = storage.openToWrite(DatasetMetadata(testMeta, RetentionPolicy(), emptyMap()))
    val record = DatasetRecord(mapOf("key1" to "value1", "key2" to 42))
    writer.write(record)

    val reader = storage.openToRead(testMeta)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals(mapOf("key1" to "value1", "key2" to 42), records[0].fields)
  }

  @Test
  fun `should write and read multiple records`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-queue-multiple", "1.0")

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    val records = listOf(
      DatasetRecord(mapOf("id" to 1, "name" to "Alice")),
      DatasetRecord(mapOf("id" to 2, "name" to "Bob")),
      DatasetRecord(mapOf("id" to 3, "name" to "Charlie"))
    )

    records.forEach { writer.write(it) }
    val reader = storage.openToRead(m)
    val readRecords = reader.iterate().toList()

    assertEquals(3, readRecords.size)
    assertEquals(mapOf("id" to 1, "name" to "Alice"), readRecords[0].fields)
    assertEquals(mapOf("id" to 2, "name" to "Bob"), readRecords[1].fields)
    assertEquals(mapOf("id" to 3, "name" to "Charlie"), readRecords[2].fields)
  }

  @Test
  fun `should count records correctly`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-queue-count", "1")

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    repeat(5) { i ->
      writer.write(DatasetRecord(mapOf("index" to i)))
    }

    val reader = storage.openToRead(m)
    val count = reader.count()
    val count1 = reader.count()

    assertEquals(5, count)
    assertEquals(5, count1)
  }

  @Test
  fun `should handle empty queue`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-queue-empty", "1")

    storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    val reader = storage.openToRead(m)
    val records = reader.iterate().toList()
    val count = reader.count()

    assertEquals(0, records.size)
    assertEquals(0, count)
  }

  @Test
  fun `should persist data across reader instances`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-queue-persist", "1")

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.write(DatasetRecord(mapOf("test" to "persistence")))

    val reader1 = storage.openToRead(m)
    val records1 = reader1.iterate().toList()
    assertEquals(1, records1.size)

    val reader2 = storage.openToRead(m)
    val records2 = reader2.iterate().toList()
    assertEquals(1, records2.size)
    assertEquals(records1[0].fields, records2[0].fields)
  }

  @Test
  fun `should handle complex nested data structures`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-queue-nested", "1")
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    val complexRecord = DatasetRecord(
      mapOf(
        "simple" to "value",
        "number" to 123,
        "nested" to mapOf("inner" to "data", "count" to 42),
        "list" to listOf(1, 2, 3)
      )
    )
    writer.write(complexRecord)

    val reader = storage.openToRead(m)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals("value", records[0].fields["simple"])
    assertEquals(123, records[0].fields["number"])
  }

  @Test
  fun `should handle null values in fields`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-queue-null", "1")

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    val record = DatasetRecord(
      mapOf(
        "name" to "Alice",
        "age" to 30,
        "address" to null
      )
    )
    writer.write(record)

    val reader = storage.openToRead(m)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals("Alice", records[0].fields["name"])
    assertEquals(30, records[0].fields["age"])
    assertEquals(null, records[0].fields["address"])
  }

  @Test
  fun `should handle null values in nested structures`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-queue-null-nested", "1")

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    val record = DatasetRecord(
      mapOf(
        "user" to mapOf("name" to "Bob", "email" to null),
        "tags" to listOf("kotlin", null, "testing"),
        "metadata" to null
      )
    )
    writer.write(record)

    val reader = storage.openToRead(m)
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
    val m = DatasetIdentity("test-queue-all-null", "1")

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    val record = DatasetRecord(
      mapOf(
        "field1" to null,
        "field2" to null,
        "field3" to null
      )
    )
    writer.write(record)

    val reader = storage.openToRead(m)
    val records = reader.iterate().toList()

    assertEquals(1, records.size)
    assertEquals(null, records[0].fields["field1"])
    assertEquals(null, records[0].fields["field2"])
    assertEquals(null, records[0].fields["field3"])
  }

  @Test
  fun `should apply size-based retention`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir, retentionFrequency = 2))
    val m = DatasetIdentity("test-queue-size-retention", "1")
    val retentionPolicy = RetentionPolicy(maxSizeBytes = 1)
    val writer = storage.openToWrite(DatasetMetadata(m, retentionPolicy, emptyMap()))
    writer.write(DatasetRecord(mapOf("data" to "first")))
    Thread.sleep(1000)
    writer.write(DatasetRecord(mapOf("data" to "second")))

    // During writing, shrink preserves the last file
    val versionDir = tempDir.resolve(m.name).resolve(m.version)
    val cq4Files = versionDir.listDirectoryEntries("*.cq4")
    assertEquals(1, cq4Files.size)

    // On close, purge removes all over-budget files — version dir is cleaned up
    writer.close()
    assertFalse(versionDir.exists())
  }

  @Test
  fun `should apply time-based retention`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir, retentionFrequency = 1))
    val m = DatasetIdentity("test-queue-time-retention", "1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)
    val retentionPolicy = RetentionPolicy(maxAge = 1.seconds)
    val writer = storage.openToWrite(DatasetMetadata(m, retentionPolicy, emptyMap()))
    writer.write(DatasetRecord(mapOf("data" to "first")))
    Thread.sleep(2000)
    writer.write(DatasetRecord(mapOf("data" to "second")))
    writer.close()

    assertEquals(1, versionDir.listDirectoryEntries("*.cq4").size)
  }

  @Test
  fun `should not apply retention when no policy is set`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir, retentionFrequency = 2))
    val m = DatasetIdentity("test-queue-no-retention", "1")
    val retentionPolicy = RetentionPolicy()
    val writer = storage.openToWrite(DatasetMetadata(m, retentionPolicy, emptyMap()))
    writer.write(DatasetRecord(mapOf("data" to "first")))
    Thread.sleep(1000) // roll cycle close timeout
    writer.write(DatasetRecord(mapOf("data" to "second")))

    val reader = storage.openToRead(m)
    val data = reader.iterate().toList()
    assertEquals(2, data.size)
    assertEquals(listOf("first", "second"), data.map { it.fields["data"] })
  }

  @Test
  fun `list returns metadata with retention`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val retention = RetentionPolicy(maxSizeBytes = 512, maxAge = 3.hours)
    val m1 = DatasetMetadata(DatasetIdentity("ds-a", "v1"), retention, emptyMap())
    val m2 = DatasetMetadata(DatasetIdentity("ds-b", "v2"), RetentionPolicy(), emptyMap())
    storage.openToWrite(m1)
    storage.openToWrite(m2)

    val listed = storage.list().sortedBy { it.id.name }
    assertEquals(2, listed.size)
    assertEquals("ds-a", listed[0].id.name)
    assertEquals(512L, listed[0].retention.maxSizeBytes)
    assertEquals(3.hours, listed[0].retention.maxAge)
    assertEquals("ds-b", listed[1].id.name)
    assertEquals(null, listed[1].retention.maxSizeBytes)
    assertEquals(null, listed[1].retention.maxAge)
  }

  @Test
  fun `list returns metadata with fields`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val fields1 = mapOf("x" to "kotlin.Double", "y" to "kotlin.Double", "label" to "kotlin.String")
    val fields2 = mapOf("x" to "kotlin.Double", "y" to "kotlin.Double")
    val m1 = DatasetMetadata(DatasetIdentity("ds-fields", "v1"), RetentionPolicy(), fields1)
    val m2 = DatasetMetadata(DatasetIdentity("ds-fields", "v2"), RetentionPolicy(), fields2)
    storage.openToWrite(m1)
    storage.openToWrite(m2)

    val listed = storage.list().filter { it.id.name == "ds-fields" }.sortedBy { it.id.version }
    assertEquals(2, listed.size)
    assertEquals(fields1, listed[0].fields)
    assertEquals(fields2, listed[1].fields)
  }

  @Test
  fun `writer close removes version with no records`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-purge-empty", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    assertTrue(versionDir.exists())
    writer.close()

    assertFalse(versionDir.exists())
  }

  @Test
  fun `storage close removes dataset with no versions`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-purge-dataset", "v1")
    val datasetDir = tempDir.resolve(m.name)

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.close() // removes empty version dir
    assertTrue(datasetDir.exists()) // dataset dir still exists (may have stale files)

    storage.close()
    assertFalse(datasetDir.exists())
  }

  @Test
  fun `retention deletes all records then close purges version and dataset`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir, retentionFrequency = 1))
    val m = DatasetIdentity("test-purge-retained", "v1")
    val datasetDir = tempDir.resolve(m.name)
    val versionDir = datasetDir.resolve(m.version)

    // maxSizeBytes=1 ensures shrink deletes all but the last file; purge on close deletes all
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxSizeBytes = 1), emptyMap()))
    writer.write(DatasetRecord(mapOf("data" to "first")))
    assertTrue(versionDir.listDirectoryEntries("*.cq4").isNotEmpty())

    writer.close()
    assertFalse(versionDir.exists())

    storage.close()
    assertFalse(datasetDir.exists())
  }

  @Test
  fun `should skip writes exceeding maxWriteRpm`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("test-queue-rate-limit", "1")

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxWriteRpm = 5), emptyMap()))
    repeat(10) { i ->
      writer.write(DatasetRecord(mapOf("index" to i)))
    }

    val reader = storage.openToRead(m)
    val records = reader.iterate().toList()

    assertEquals(5, records.size)
  }
}
