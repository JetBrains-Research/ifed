package org.jetbrains.ifed.dataset.chronicleQueue

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.jetbrains.ifed.dataset.common.DeclaredDatasetWriterImpl
import org.jetbrains.ifed.dataset.common.datasetFieldTypesMatch
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

// exercises the real Chronicle Queue storage the mocked-DatasetStorage unit tests cannot: coerce -> serialize -> disk
class DeclaredDatasetWriterChronicleQueueTest {
  @TempDir
  lateinit var tempDir: Path

  private val schema = mapOf("userId" to "int64", "score" to "float32", "ok" to "bool", "tag" to "string")

  @Test
  fun `values round-trip as the declared types`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy()).use {
      it.write(mapOf("userId" to 42, "score" to 0.5, "ok" to true, "tag" to "x"))
    }

    val meta = storage.list().single()
    val fields = storage.openToRead(meta.id).use { r -> r.iterate().toList() }.single().fields

    assertEquals(42L, fields["userId"])
    assertTrue(fields["userId"] is Long, "int64 must store a Long")
    assertEquals(0.5f, fields["score"])
    assertTrue(fields["score"] is Float, "float32 must store a Float, not widen to Double")
    assertEquals(true, fields["ok"])
    assertEquals("x", fields["tag"])
  }

  @Test
  fun `a null survives the queue as a null rather than a default value`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy()).use {
      // absent, explicitly null, and uncoercible all become null
      it.write(mapOf("userId" to 1L, "score" to null, "ok" to "not a bool"))
    }

    val meta = storage.list().single()
    val fields = storage.openToRead(meta.id).use { r -> r.iterate().toList() }.single().fields

    assertEquals(1L, fields["userId"])
    assertEquals(setOf("ok", "score", "tag", "userId"), fields.keys)
    assertNull(fields["score"], "an explicit null must not become 0.0 on disk")
    assertNull(fields["ok"], "an uncoercible value must not become false on disk")
    assertNull(fields["tag"], "an absent field must not become an empty string on disk")
  }

  @Test
  fun `meta file on disk has sorted field order and canonical type names`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy()).use {
      it.write(mapOf("userId" to 1L, "score" to 1.0, "ok" to false, "tag" to "t"))
    }

    val meta = storage.list().single()
    assertEquals(
      mapOf("ok" to "kotlin.Boolean", "score" to "kotlin.Float", "tag" to "kotlin.String", "userId" to "kotlin.Long"),
      meta.fields,
    )
    val metaText = tempDir.resolve("Clicks").resolve(meta.id.version).resolve(".meta").readText()
    assertTrue(metaText.indexOf("\"ok\"") < metaText.indexOf("\"score\""), "on-disk field order is sorted")
    assertTrue(metaText.indexOf("\"score\"") < metaText.indexOf("\"tag\""))
  }

  @Test
  fun `two different schemas for one dataset name produce two version directories`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    DeclaredDatasetWriterImpl("Clicks", mapOf("a" to "int64"), storage, RetentionPolicy())
      .use { it.write(mapOf("a" to 1L)) }
    DeclaredDatasetWriterImpl("Clicks", mapOf("a" to "int64", "b" to "int64"), storage, RetentionPolicy())
      .use { it.write(mapOf("a" to 1L, "b" to 2L)) }

    assertEquals(2, tempDir.resolve("Clicks").listDirectoryEntries().count { it.name != ".meta" })
    assertEquals(2, storage.list().count { it.id.name == "Clicks" })
  }

  @Test
  fun `a wider schema still satisfies a reader requiring the smaller field set`() = runTest {
    val storage = ChronicleQueueDatasetStorage(ChronicleQueueDatasetStorageContext(tempDir))
    DeclaredDatasetWriterImpl("Clicks", mapOf("a" to "int64"), storage, RetentionPolicy())
      .use { it.write(mapOf("a" to 1L)) }
    DeclaredDatasetWriterImpl("Clicks", mapOf("a" to "int64", "b" to "int64"), storage, RetentionPolicy())
      .use { it.write(mapOf("a" to 2L, "b" to 3L)) }

    val matching = storage.list().filter {
      it.id.name == "Clicks" && it.fields["a"]?.let { type -> datasetFieldTypesMatch("int64", type) } == true
    }
    assertEquals(2, matching.size, "both versions carry field 'a'")

    val narrower = storage.list().filter { it.id.name == "Clicks" && it.fields.keys.containsAll(setOf("a", "b")) }
    assertEquals(1, narrower.size, "only the wider version carries 'b'")
  }

  @Test
  fun `records survive writer and storage close, then reopening the storage`() = runTest {
    val ctx = ChronicleQueueDatasetStorageContext(tempDir)
    val version = ChronicleQueueDatasetStorage(ctx).use { storage ->
      DeclaredDatasetWriterImpl("Clicks", mapOf("a" to "int64"), storage, RetentionPolicy())
        .use { it.write(mapOf("a" to 7L)) }
      storage.list().single().id
    }

    ChronicleQueueDatasetStorage(ctx).use { reopened ->
      val records = reopened.openToRead(version).use { r -> r.iterate().toList() }
      assertEquals(7L, records.single().fields["a"])
    }
  }
}
