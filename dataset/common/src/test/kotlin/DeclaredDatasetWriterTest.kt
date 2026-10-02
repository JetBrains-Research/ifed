package org.jetbrains.ifed.dataset.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.*
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeclaredDatasetWriterTest {
  private lateinit var listAppender: ListAppender<ILoggingEvent>
  private lateinit var writerLogger: Logger

  @BeforeEach
  fun setUp() {
    writerLogger = LoggerFactory.getLogger(DeclaredDatasetWriterImpl::class.java) as Logger
    listAppender = ListAppender<ILoggingEvent>().also { it.start() }
    writerLogger.addAppender(listAppender)
  }

  @AfterEach
  fun tearDown() {
    writerLogger.detachAppender(listAppender)
  }

  private fun mockStorage(): Pair<DatasetStorage, DatasetWriter> {
    val delegate = mockk<DatasetWriter>(relaxed = true)
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } returns delegate
    return storage to delegate
  }

  private fun recordingStorage(): Pair<DatasetStorage, RecordingDatasetWriter> {
    val delegate = RecordingDatasetWriter()
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } returns delegate
    return storage to delegate
  }

  private class RecordingDatasetWriter : DatasetWriter {
    val written = mutableListOf<Map<String, Any?>>()

    override suspend fun write(record: DatasetRecord) {
      written.add(LinkedHashMap(record.fields))
    }

    override fun close() {}
  }

  @Test
  fun `int32 field stores an Int and narrows a wider numeric input`() = runTest {
    val schema = mapOf("amount" to "int32")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("amount" to 7L))

    assertEquals(1, delegate.written.size)
    assertEquals(7, delegate.written[0]["amount"])
    assertTrue(delegate.written[0]["amount"] is Int)
  }

  @Test
  fun `int64 field stores a Long and widens a narrower numeric input`() = runTest {
    val schema = mapOf("amount" to "int64")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("amount" to 7))

    assertEquals(1, delegate.written.size)
    assertEquals(7L, delegate.written[0]["amount"])
    assertTrue(delegate.written[0]["amount"] is Long)
  }

  @Test
  fun `float32 field stores a Float and does not widen to Double`() = runTest {
    val schema = mapOf("score" to "float32")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("score" to 1.5))

    assertEquals(1, delegate.written.size)
    assertEquals(1.5f, delegate.written[0]["score"])
    assertTrue(delegate.written[0]["score"] is Float)
  }

  @Test
  fun `float64 field stores a Double`() = runTest {
    val schema = mapOf("score" to "float64")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("score" to 2))

    assertEquals(1, delegate.written.size)
    assertEquals(2.0, delegate.written[0]["score"])
    assertTrue(delegate.written[0]["score"] is Double)
  }

  @Test
  fun `bool field stores a Boolean`() = runTest {
    val schema = mapOf("flag" to "bool")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("flag" to true))

    assertEquals(1, delegate.written.size)
    assertEquals(true, delegate.written[0]["flag"])
  }

  @Test
  fun `string field stores a String`() = runTest {
    val schema = mapOf("label" to "string")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("label" to "hi"))

    assertEquals(1, delegate.written.size)
    assertEquals("hi", delegate.written[0]["label"])
  }

  @Test
  fun `int32 given a String stores null and warns once`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", mapOf("amount" to "int32"), storage, RetentionPolicy())

    writer.write(mapOf("amount" to "not a number"))
    writer.write(mapOf("amount" to "still not a number"))

    assertEquals(2, delegate.written.size)
    assertNull(delegate.written[0]["amount"])
    assertEquals(1, listAppender.list.size, "a schema typo warns once, not per record")
    assertEquals(Level.WARN, listAppender.list[0].level)
    val message = listAppender.list[0].formattedMessage
    assertTrue(message.contains("amount"))
    assertTrue(message.contains("kotlin.Int"))
    assertTrue(message.contains("String"))
  }

  @Test
  fun `a declared field absent from the record is stored as null`() = runTest {
    val schema = mapOf("amount" to "int32", "label" to "string")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("amount" to 1))

    assertEquals(1, delegate.written.size)
    assertEquals(1, delegate.written[0]["amount"])
    assertEquals(setOf("amount", "label"), delegate.written[0].keys)
    assertNull(delegate.written[0]["label"])
  }

  @Test
  fun `an explicit null for a declared field is stored as null`() = runTest {
    val schema = mapOf("amount" to "int32", "label" to "string")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("amount" to 1, "label" to null))

    assertEquals(1, delegate.written.size)
    assertNull(delegate.written[0]["label"])
  }

  @Test
  fun `a key absent from the schema is dropped without a warning and not stored`() = runTest {
    val schema = mapOf("amount" to "int32")
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("amount" to 1, "extra" to "ignored"))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("amount"), delegate.written[0].keys)
  }

  @Test
  fun `meta field order is sorted by name regardless of the schema map's insertion order`() {
    val schema = linkedMapOf("zeta" to "int32", "alpha" to "int32", "mid" to "int32")
    val metadataSlot = slot<DatasetMetadata>()
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(capture(metadataSlot)) } returns mockk<DatasetWriter>(relaxed = true)

    DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    assertEquals(listOf("alpha", "mid", "zeta"), metadataSlot.captured.fields.keys.toList())
  }

  @Test
  fun `a rejected value leaks nothing into the next record`() = runTest {
    val (storage, delegate) = recordingStorage()
    val schema = mapOf("amount" to "int32", "label" to "string")
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    writer.write(mapOf("amount" to 7, "label" to 5))
    writer.write(mapOf("amount" to 1, "label" to "ok"))

    assertNull(delegate.written[0]["label"])
    assertEquals(7, delegate.written[0]["amount"])
    assertEquals(1, delegate.written[1]["amount"])
    assertEquals("ok", delegate.written[1]["label"])
  }

  @Test
  fun `a value outside the declared integer range stores null instead of wrapping`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", mapOf("amount" to "int32"), storage, RetentionPolicy())

    writer.write(mapOf("amount" to 5_000_000_000L))

    assertNull(delegate.written[0]["amount"], "705032704 must not be stored")
  }

  @Test
  fun `a narrow width stores null for the value the materializer would refuse`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", mapOf("pixel" to "uint8"), storage, RetentionPolicy())

    writer.write(mapOf("pixel" to 300))
    writer.write(mapOf("pixel" to -1))
    writer.write(mapOf("pixel" to 200))

    assertNull(delegate.written[0]["pixel"])
    assertNull(delegate.written[1]["pixel"])
    assertEquals(200.toUByte(), delegate.written[2]["pixel"])
  }

  @Test
  fun `NaN and infinity store null for an integer field`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", mapOf("amount" to "int32"), storage, RetentionPolicy())

    writer.write(mapOf("amount" to Double.NaN))
    writer.write(mapOf("amount" to Double.POSITIVE_INFINITY))

    assertNull(delegate.written[0]["amount"])
    assertNull(delegate.written[1]["amount"])
  }

  @Test
  fun `fractional input still truncates into an integer field`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", mapOf("amount" to "int32"), storage, RetentionPolicy())

    writer.write(mapOf("amount" to 3.9))

    assertEquals(3, delegate.written[0]["amount"])
  }

  @Test
  fun `float saturation is left alone, matching the materializer`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", mapOf("score" to "float32"), storage, RetentionPolicy())

    writer.write(mapOf("score" to 1e300))

    assertEquals(Float.POSITIVE_INFINITY, delegate.written[0]["score"])
  }

  @Test
  fun `int64 accepts the full Long range`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", mapOf("amount" to "int64"), storage, RetentionPolicy())

    writer.write(mapOf("amount" to Long.MAX_VALUE))

    assertEquals(Long.MAX_VALUE, delegate.written[0]["amount"])
  }

  @Test
  fun `a bracketed tensor type is rejected at construction`() {
    val (storage, _) = mockStorage()

    val ex = assertFailsWith<IllegalArgumentException> {
      DeclaredDatasetWriterImpl("Clicks", mapOf("vec" to "float32[3]"), storage, RetentionPolicy())
    }

    assertTrue(ex.message.orEmpty().contains("unsupported type"))
    assertTrue(ex.message.orEmpty().contains("float32[3]"))
  }

  @Test
  fun `empty schema throws from the constructor`() {
    val (storage, _) = mockStorage()

    val ex = assertFailsWith<IllegalArgumentException> {
      DeclaredDatasetWriterImpl("Clicks", emptyMap(), storage, RetentionPolicy())
    }

    assertTrue(ex.message.orEmpty().contains("at least one field"))
  }

  @Test
  fun `a field name failing the field name pattern throws from the constructor`() {
    val (storage, _) = mockStorage()
    val schema = mapOf("1bad" to "int32")

    val ex = assertFailsWith<IllegalArgumentException> {
      DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())
    }

    assertTrue(ex.message.orEmpty().contains("1bad"))
  }

  @Test
  fun `an unsupported declared type throws from the constructor`() {
    val (storage, _) = mockStorage()
    // what a hive-written .meta used to report for a tensor column, fed back through inferIfedSchema
    val schema = mapOf("amount" to "kotlin.collections.List")

    val ex = assertFailsWith<IllegalArgumentException> {
      DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())
    }

    assertTrue(ex.message.orEmpty().contains("unsupported type"))
    assertTrue(ex.message.orEmpty().contains("kotlin.collections.List"))
  }

  @Test
  fun `the narrow safetensors widths are accepted and coerced to their storage box`() = runTest {
    val schema = mapOf("half" to "float16", "small" to "int8")
    val (storage, delegate) = recordingStorage()

    DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())
      .use { it.write(mapOf("half" to 1.5, "small" to 7L)) }

    assertEquals(1.5f, delegate.written.single()["half"])
    assertEquals(7.toByte(), delegate.written.single()["small"])
  }

  @Test
  fun `write after close throws IllegalStateException naming the writer`() = runTest {
    val schema = mapOf("amount" to "int32")
    val (storage, delegate) = mockStorage()
    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())
    writer.close()

    val ex = assertFailsWith<IllegalStateException> {
      writer.write(mapOf("amount" to 1))
    }

    assertTrue(ex.message.orEmpty().contains("Declared dataset writer"))
    assertTrue(ex.message.orEmpty().contains("Clicks"))
    coVerify(exactly = 0) { delegate.write(any()) }
  }

  @Test
  fun `scalar-only schema produces the same version as DatasetIdentity computed from its canonical types`() {
    val schema = mapOf("amount" to "int32", "score" to "float64", "label" to "string")
    val metadataSlot = slot<DatasetMetadata>()
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(capture(metadataSlot)) } returns mockk<DatasetWriter>(relaxed = true)

    DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())

    // recomputed independently: a change to canonicalization must fail this, not just mirror it
    val expected = DatasetIdentity.of("Clicks", schema.mapValues { canonicalTypeName(it.value) })
    assertEquals(expected.version, metadataSlot.captured.id.version)
  }

  @Test
  fun `the delegate opens exactly once at construction and stays the same across multiple writes`() = runTest {
    val schema = mapOf("amount" to "int32")
    val (storage, _) = mockStorage()

    val writer = DeclaredDatasetWriterImpl("Clicks", schema, storage, RetentionPolicy())
    verify(exactly = 1) { storage.openToWrite(any()) }

    writer.write(mapOf("amount" to 1))
    writer.write(mapOf("amount" to 2))

    verify(exactly = 1) { storage.openToWrite(any()) }
  }
}
