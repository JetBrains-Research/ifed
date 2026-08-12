package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.common.DynamicDatasetWriterImpl
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertTrue

// exercises the real Chronicle Queue storage the mocked-DatasetStorage unit tests cannot: normalize -> serialize -> disk
class DynamicDatasetWriterChronicleQueueTest {
  @TempDir
  lateinit var tempDir: Path

  @Test
  fun `values written through the dynamic writer round-trip as normalized types`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("userId" to 42, "score" to 0.5f, "ok" to true, "tag" to "x"))
    writer.close()

    val meta = storage.list().single()
    val records = storage.openToRead(meta.id).iterate().toList()

    assertEquals(1, records.size)
    val fields = records[0].fields
    assertEquals(42L, fields["userId"])
    assertTrue(fields["userId"] is Long, "Int must widen to Long")
    assertEquals(0.5, fields["score"])
    assertTrue(fields["score"] is Double, "Float must widen to Double")
    assertEquals(true, fields["ok"])
    assertEquals("x", fields["tag"])
  }

  @Test
  fun `meta file on disk has sorted field order and widened type names`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    // insertion order is reversed on purpose: the sort must come from the writer, not the caller's map
    writer.write(linkedMapOf("userId" to 42, "tag" to "x", "ok" to true, "score" to 0.5f))
    writer.close()

    val meta = storage.list().single()
    assertEquals(listOf("ok", "score", "tag", "userId"), meta.fields.keys.toList())
    assertEquals(
      mapOf("ok" to "kotlin.Boolean", "score" to "kotlin.Double", "tag" to "kotlin.String", "userId" to "kotlin.Long"),
      meta.fields,
    )

    val metaText = tempDir.resolve(meta.id.name).resolve(meta.id.version).resolve(".meta").readText()
    val positions = listOf("\"ok\"", "\"score\"", "\"tag\"", "\"userId\"").map { metaText.indexOf(it) }
    assertEquals(positions.sorted(), positions, "field keys must appear on disk in sorted order: $metaText")
  }

  @Test
  fun `two shapes for one dataset name produce two version directories`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("userId" to 1L))
    writer.write(mapOf("userId" to 2L, "score" to 1.5))
    writer.close()

    val versionDirs = tempDir.resolve("Clicks").listDirectoryEntries().map { it.name }.toSet()
    assertEquals(2, versionDirs.size)

    val listed = storage.list().filter { it.id.name == "Clicks" }
    assertEquals(2, listed.size)
    assertEquals(versionDirs, listed.map { it.id.version }.toSet())
  }

  @Test
  fun `a superset shape still satisfies a reader requiring the smaller field set`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("userId" to 1L, "score" to 1.5)) // superset shape
    writer.write(mapOf("userId" to 2L)) // narrower shape
    writer.close()

    // reproduces AgentRuntime.resolveDatasets' real matching predicate (AgentRuntime.kt:251)
    fun matching(required: Set<String>) =
      storage.list().filter { it.id.name == "Clicks" && it.fields.keys.containsAll(required) }

    assertEquals(2, matching(setOf("userId")).size)
    assertEquals(1, matching(setOf("userId", "score")).size)
  }

  @Test
  fun `records survive writer and storage close, then reopening the storage`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("userId" to 42L))
    writer.close()
    storage.close()

    val reopened = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    val meta = reopened.list().single()
    val records = reopened.openToRead(meta.id).iterate().toList()

    assertEquals(1, records.size)
    assertEquals(42L, records[0].fields["userId"])
    reopened.close()
  }
}
