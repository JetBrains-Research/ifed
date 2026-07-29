package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetIdentity
import org.jetbrains.ifed.dataset.api.DatasetMetadata
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

class ChronicleQueueSharingTest {
  @TempDir
  lateinit var tempDir: Path

  @Test
  fun `sweep with size retention does not delete records under a live writer`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestHistorySweepSizeRetention", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    // maxSizeBytes=0 makes shrink(guardLast = false) delete the live .cq4 file unless the purge is suppressed
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxSizeBytes = 0), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one")))
    val reader = storage.openToRead(m)

    // AgentRuntime.start()-style retention sweep: reopen and immediately close every dataset
    storage.list().forEach { storage.openToWrite(it).close() }

    assertTrue(versionDir.exists())
    assertTrue(versionDir.listDirectoryEntries("*.cq4").isNotEmpty())
    assertTrue(versionDir.resolve(".meta").exists())
    assertEquals(listOf("one"), reader.iterate().toList().map { it.fields["event"] })
  }

  @Test
  fun `positive size cap smaller than one queue file keeps the newest record`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestPositiveSizeCap", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    // a positive cap, however small, always keeps the newest .cq4 rather than deleting everything
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxSizeBytes = 1000), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one")))
    writer.close()

    assertTrue(versionDir.exists())
    assertTrue(versionDir.listDirectoryEntries("*.cq4").isNotEmpty())
    assertTrue(versionDir.resolve(".meta").exists())

    val reader = storage.openToRead(m)
    assertEquals(listOf("one"), reader.iterate().toList().map { it.fields["event"] })
  }

  @Test
  fun `positive age bound keeps the newest file even when expired`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestPositiveAgeBound", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    // 1.seconds selects the SECONDLY roll cycle; a positive bound always keeps the newest .cq4
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxAge = 1.seconds), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one")))
    Thread.sleep(2500) // lets the only file's 1000ms cycle fall past the age cutoff before it closes
    writer.close()

    assertTrue(versionDir.exists())
    assertTrue(versionDir.listDirectoryEntries("*.cq4").isNotEmpty())

    val reader = storage.openToRead(m)
    assertEquals(listOf("one"), reader.iterate().toList().map { it.fields["event"] })
  }

  @Test
  fun `AgentRuntime start sweep does not destroy version dir for writer with no records yet`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestFreshProfile", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)
    storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))

    storage.list().forEach { storage.openToWrite(it).close() }

    assertTrue(versionDir.exists())
  }

  @Test
  fun `reader survives writer close and keeps version dir alive while reader is open`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestSharedQueue", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one")))
    val reader = storage.openToRead(m) // shares the writer's read-write queue entry

    writer.close()

    assertTrue(versionDir.exists())
    assertEquals(listOf("one"), reader.iterate().toList().map { it.fields["event"] })
  }

  @Test
  fun `closing reader then writer runs the empty version purge on writer close`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestReverseOrder", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    val reader = storage.openToRead(m)

    reader.close()
    writer.close() // writer is now the last handle on the path

    assertFalse(versionDir.exists())
  }

  @Test
  fun `reader closing last runs the writers pending retention purge`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestPendingPurge", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    // maxSizeBytes=0 makes the pending purge delete every file once it runs
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxSizeBytes = 0), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one"))) // gives openToRead a real .cq4 to share, not EmptyDatasetReader
    val reader = storage.openToRead(m) // shares the writer's queue entry

    writer.close() // not the last handle: its purge is only recorded, not run

    assertTrue(versionDir.exists())
    assertTrue(versionDir.listDirectoryEntries("*.cq4").isNotEmpty())

    reader.close() // last handle: runs the writer's recorded purge

    assertFalse(versionDir.exists())
  }

  @Test
  fun `reader opened before any writer suppresses purge when writer closes`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestReaderFirst", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    val seed = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    seed.write(DatasetRecord(mapOf("event" to "one")))
    seed.close() // nothing to purge: the .cq4 file survives and gives the reader a real entry to acquire

    val reader = storage.openToRead(m) // .cq4 already exists: acquires a real read-only entry, not EmptyDatasetReader

    // maxSizeBytes=0 makes this transient writer's purge delete everything if it were ever allowed to run
    storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxSizeBytes = 0), emptyMap())).close()

    assertTrue(versionDir.exists())
    assertEquals(listOf("one"), reader.iterate().toList().map { it.fields["event"] })
  }

  @Test
  fun `writer close is idempotent and does not strand a live sibling writer`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestWriterIdempotent", "v1")
    val metadata = DatasetMetadata(m, RetentionPolicy(), emptyMap())

    val writer1 = storage.openToWrite(metadata)
    val writer2 = storage.openToWrite(metadata) // shares writer1's queue entry
    writer1.write(DatasetRecord(mapOf("event" to "one")))

    writer1.close()
    writer1.close() // idempotent: must not decrement the ref count a second time

    writer2.write(DatasetRecord(mapOf("event" to "two")))
    writer2.close()

    val reader = storage.openToRead(m)
    val records = reader.iterate().toList().map { it.fields["event"] }
    assertEquals(listOf("one", "two"), records)
  }

  @Test
  fun `reader close is idempotent and does not strand the writer sharing its queue`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestReaderIdempotent", "v1")
    val metadata = DatasetMetadata(m, RetentionPolicy(), emptyMap())

    val writer = storage.openToWrite(metadata)
    writer.write(DatasetRecord(mapOf("event" to "seed"))) // gives the reader a real .cq4 to share
    val reader = storage.openToRead(m) // shares the writer's queue entry

    reader.close()
    reader.close() // idempotent: must not decrement the ref count a second time

    writer.write(DatasetRecord(mapOf("event" to "one"))) // still-open sibling keeps working
    writer.close()

    val newReader = storage.openToRead(m)
    val records = newReader.iterate().toList().map { it.fields["event"] }
    assertEquals(listOf("seed", "one"), records)
  }

  @Test
  fun `writer write after close throws IllegalStateException`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestWriteAfterClose", "v1")
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.close()

    assertFailsWith<IllegalStateException> {
      writer.write(DatasetRecord(mapOf("k" to "v")))
    }
  }

  @Test
  fun `reader count after close throws IllegalStateException`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestCountAfterClose", "v1")
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.write(DatasetRecord(mapOf("k" to "v")))
    val reader = storage.openToRead(m)
    reader.close()

    assertFailsWith<IllegalStateException> {
      reader.count()
    }
  }

  @Test
  fun `reader iterate after close throws IllegalStateException once consumed`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestIterateAfterClose", "v1")
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.write(DatasetRecord(mapOf("k" to "v")))
    val reader = storage.openToRead(m)
    reader.close()

    val sequence = reader.iterate() // building the sequence is lazy, the check fires on consumption
    assertFailsWith<IllegalStateException> {
      sequence.toList()
    }
  }

  @Test
  fun `failed openToWrite with zero maxWriteRpm releases its handle so a later close still purges`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestFailedOpen", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    assertFailsWith<IllegalArgumentException> {
      storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxWriteRpm = 0), emptyMap()))
    }

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.close()

    assertFalse(versionDir.exists())
  }

  @Test
  fun `reader closed on a path does not break a later reader on the same path`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestReaderThenReader", "v1")
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one")))

    val reader1 = storage.openToRead(m)
    reader1.iterate().toList()
    reader1.close()

    val reader2 = storage.openToRead(m)
    val records = reader2.iterate().toList().map { it.fields["event"] }
    assertEquals(listOf("one"), records)
  }

  @Test
  fun `concurrent opens and closes of readers and writers leave records intact`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestConcurrentSharing", "v1")
    val metadata = DatasetMetadata(m, RetentionPolicy(), emptyMap())

    val seedWriter = storage.openToWrite(metadata)
    seedWriter.write(DatasetRecord(mapOf("event" to "seed"))) // keeps the entry alive for the whole storm

    val errors = ConcurrentLinkedQueue<Throwable>()
    val threads = (1..8).map { i ->
      Thread {
        try {
          if (i % 2 == 0) {
            storage.openToWrite(metadata).close()
          } else {
            val reader = storage.openToRead(m)
            runBlocking { reader.count() }
            reader.close()
          }
        } catch (e: Throwable) {
          errors.add(e)
        }
      }
    }
    threads.forEach { it.start() }
    threads.forEach { it.join() }
    seedWriter.close()

    assertEquals(emptyList(), errors.toList())
    val reader = storage.openToRead(m)
    val records = reader.iterate().toList().map { it.fields["event"] }
    assertEquals(listOf("seed"), records)
  }

  @Test
  fun `writer then reader on one path share a single queue instance`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestQueueCountShared", "v1")

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one"))) // gives the reader a real .cq4 to share
    storage.openToRead(m)

    assertEquals(1, storage.openQueueCount())
  }

  @Test
  fun `reader then writer on one path use two rival queue instances`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestQueueCountRival", "v1")

    val seed = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    seed.write(DatasetRecord(mapOf("event" to "one")))
    seed.close()

    storage.openToRead(m) // .cq4 already exists: acquires a real read-only entry, not EmptyDatasetReader
    storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))

    assertEquals(2, storage.openQueueCount())
  }

  @Test
  fun `reader on a fresh storage instance reads records through the read-only path`() = runTest {
    val m = DatasetIdentity("TestReadOnlyPath", "v1")
    val metadata = DatasetMetadata(m, RetentionPolicy(), emptyMap())

    val storageA = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val writer = storageA.openToWrite(metadata)
    writer.write(DatasetRecord(mapOf("event" to "one")))
    writer.close()
    storageA.close()

    // fresh instance, empty in-memory state: no read-write entry to share, forces the readOnly(true) build
    val storageB = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val reader = storageB.openToRead(m)
    assertEquals(listOf("one"), reader.iterate().toList().map { it.fields["event"] })
  }

  @Test
  fun `stale writer handle release after storage close does not evict a fresh entry on the same path`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestStorageCloseLive", "v1")
    val metadata = DatasetMetadata(m, RetentionPolicy(), emptyMap())

    val writer1 = storage.openToWrite(metadata)
    writer1.write(DatasetRecord(mapOf("event" to "one")))

    storage.close() // force-closes writer1's queue and warns, clearing the map

    val writer2 = storage.openToWrite(metadata) // same path, same map: a fresh entry under writer1's old key

    writer1.close() // stale handle: must not throw, and must not evict writer2's fresh entry

    assertEquals(1, storage.openQueueCount())
    writer2.write(DatasetRecord(mapOf("event" to "two")))
    writer2.close()

    val reader = storage.openToRead(m)
    val records = reader.iterate().toList().map { it.fields["event"] }
    assertEquals(listOf("one", "two"), records)
  }

  @Test
  fun `count between partial iterate calls does not disturb the iterate cursor`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestIterateCountSplit", "v1")
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    listOf("one", "two", "three").forEach { writer.write(DatasetRecord(mapOf("event" to it))) }

    val reader = storage.openToRead(m)
    val iterator = reader.iterate().iterator()
    val first = iterator.next()

    val count = reader.count() // uses its own cached tailer, must not reset the iterate() cursor above

    val rest = mutableListOf<DatasetRecord>()
    while (iterator.hasNext()) rest.add(iterator.next())

    assertEquals("one", first.fields["event"])
    assertEquals(3L, count)
    assertEquals(listOf("two", "three"), rest.map { it.fields["event"] })
  }

  @Test
  fun `repeated iterate calls on one reader each return the full record set`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestRepeatedIterate", "v1")
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    listOf("one", "two").forEach { writer.write(DatasetRecord(mapOf("event" to it))) }

    val reader = storage.openToRead(m)
    val first = reader.iterate().toList().map { it.fields["event"] }
    val second = reader.iterate().toList().map { it.fields["event"] }

    assertEquals(listOf("one", "two"), first)
    assertEquals(listOf("one", "two"), second)
  }

  @Test
  fun `openToRead on a missing dataset creates no directory`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestNeverWritten", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    val reader = storage.openToRead(m)

    assertEquals(0L, reader.count())
    assertEquals(emptyList(), reader.iterate().toList())
    assertFalse(versionDir.exists())
  }

  @Test
  fun `declared dataset with no records reads as empty without caching a queue`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestDeclaredEmpty", "v1")
    storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap())) // creates the dir and .meta, no .cq4 yet

    val reader = storage.openToRead(m)

    assertEquals(0L, reader.count())
    assertEquals(1, storage.openQueueCount()) // only the writer's entry: the reader got EmptyDatasetReader
  }

  @Test
  fun `queue files without meta are still readable`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestLostMeta", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one")))
    writer.close()

    versionDir.resolve(".meta").deleteIfExists() // the read path must not depend on .meta at all

    val reader = storage.openToRead(m)
    assertEquals(listOf("one"), reader.iterate().toList().map { it.fields["event"] })
  }

  @Test
  fun `dataset stays readable after metadata cq4t is lost`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val m = DatasetIdentity("TestLostRollCycleIndex", "v1")
    val versionDir = tempDir.resolve(m.name).resolve(m.version)

    // maxAge=1.seconds selects the SECONDLY cycle, naming .cq4 files differently from the default
    val writer = storage.openToWrite(DatasetMetadata(m, RetentionPolicy(maxAge = 1.seconds), emptyMap()))
    writer.write(DatasetRecord(mapOf("event" to "one")))
    writer.close() // a positive maxAge always keeps the newest .cq4, so the record survives

    versionDir.resolve("metadata.cq4t").deleteIfExists() // guards our dependency on Chronicle's filename inference

    val reader = storage.openToRead(m)
    assertEquals(listOf("one"), reader.iterate().toList().map { it.fields["event"] })
  }
}
