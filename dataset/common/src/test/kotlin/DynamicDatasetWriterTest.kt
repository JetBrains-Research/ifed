package org.jetbrains.ifed.dataset.common

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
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
import java.math.BigDecimal
import java.util.TreeMap
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

private enum class Color { RED, GREEN }

private data class Pojo(val x: Int)

class DynamicDatasetWriterTest {
  private lateinit var listAppender: ListAppender<ILoggingEvent>
  private lateinit var writerLogger: Logger
  private var originalLevel: Level? = null

  @BeforeEach
  fun setUp() {
    writerLogger = LoggerFactory.getLogger(DynamicDatasetWriterImpl::class.java) as Logger
    originalLevel = writerLogger.level
    writerLogger.level = Level.TRACE
    listAppender = ListAppender<ILoggingEvent>().also { it.start() }
    writerLogger.addAppender(listAppender)
  }

  @AfterEach
  fun tearDown() {
    writerLogger.detachAppender(listAppender)
    writerLogger.level = originalLevel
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
  fun `openToWrite receives fields sorted by key with normalized meta types`() = runTest {
    val metadataSlot = slot<DatasetMetadata>()
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(capture(metadataSlot)) } returns mockk<DatasetWriter>(relaxed = true)
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("userId" to 42, "score" to 0.5f, "ok" to true, "tag" to "x"))

    val fields = metadataSlot.captured.fields
    assertEquals(listOf("ok", "score", "tag", "userId"), fields.keys.toList())
    assertEquals(
      mapOf("ok" to "kotlin.Boolean", "score" to "kotlin.Double", "tag" to "kotlin.String", "userId" to "kotlin.Long"),
      fields,
    )
  }

  @Test
  fun `write sends normalized values to the delegate in sorted field order`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("userId" to 42, "score" to 0.5f, "ok" to true, "tag" to "x"))

    assertEquals(1, delegate.written.size)
    val record = delegate.written[0]
    assertEquals(listOf("ok", "score", "tag", "userId"), record.keys.toList())
    assertEquals(true, record["ok"])
    assertEquals(0.5, record["score"])
    assertEquals("x", record["tag"])
    assertEquals(42L, record["userId"])
  }

  @Test
  fun `field set inserted in a different order yields the same version and the same meta field order`() = runTest {
    val metadataCalls = mutableListOf<DatasetMetadata>()
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } answers {
      metadataCalls.add(firstArg<DatasetMetadata>())
      mockk<DatasetWriter>(relaxed = true)
    }
    val writer1 = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    val writer2 = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer1.write(mapOf("userId" to 42, "score" to 0.5f, "ok" to true, "tag" to "x"))
    writer2.write(mapOf("tag" to "x", "ok" to true, "score" to 0.5f, "userId" to 42))

    assertEquals(2, metadataCalls.size)
    assertEquals(metadataCalls[0].id.version, metadataCalls[1].id.version)
    assertEquals(metadataCalls[0].fields.keys.toList(), metadataCalls[1].fields.keys.toList())
  }

  @Test
  fun `Byte value normalizes to Long`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("b" to 5.toByte()))

    assertEquals(1, delegate.written.size)
    assertEquals(5L, delegate.written[0]["b"])
  }

  @Test
  fun `Short value normalizes to Long`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("s" to 5.toShort()))

    assertEquals(1, delegate.written.size)
    assertEquals(5L, delegate.written[0]["s"])
  }

  @Test
  fun `Char value normalizes to String`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("c" to 'x'))

    assertEquals(1, delegate.written.size)
    assertEquals("x", delegate.written[0]["c"])
  }

  @Test
  fun `Enum value normalizes to its name as String`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("e" to Color.RED))

    assertEquals(1, delegate.written.size)
    assertEquals("RED", delegate.written[0]["e"])
  }

  @Test
  fun `CharSequence value normalizes to String`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("sb" to StringBuilder("hi")))

    assertEquals(1, delegate.written.size)
    assertEquals("hi", delegate.written[0]["sb"])
  }

  @Test
  fun `List value is omitted and the rest of the record is written`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("keep" to 1, "list" to listOf(1, 2, 3)))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1L, delegate.written[0]["keep"])
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
    val message = listAppender.list[0].formattedMessage
    assertTrue(message.contains("list"))
    assertTrue(message.contains("unsupported value type"))
  }

  @Test
  fun `BigDecimal value is omitted and the rest of the record is written`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("keep" to 1, "decimal" to BigDecimal.TEN))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1, listAppender.list.size)
    val message = listAppender.list[0].formattedMessage
    assertTrue(message.contains("decimal"))
    assertTrue(message.contains("BigDecimal"))
  }

  @Test
  fun `plain POJO value is omitted and the rest of the record is written`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("keep" to 1, "pojo" to Pojo(1)))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1, listAppender.list.size)
    val message = listAppender.list[0].formattedMessage
    assertTrue(message.contains("pojo"))
    assertTrue(message.contains("Pojo"))
  }

  @Test
  fun `record with only null and unsupported values writes nothing and never opens a writer`() = runTest {
    val storage = mockk<DatasetStorage>(relaxed = true)
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("a" to null, "b" to listOf(1, 2)))

    verify(exactly = 0) { storage.openToWrite(any()) }
    assertEquals(2, listAppender.list.size)
    assertTrue(listAppender.list.all { it.level == Level.WARN })
  }

  @Test
  fun `field name with a control character is omitted and the WARN escapes it instead of reproducing the raw byte`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    // build the control char at runtime so the source file itself stays plain ASCII
    val controlChar = 7.toChar()
    val badName = "bad" + controlChar + "name"

    writer.write(mapOf(badName to 1, "keep" to 2))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
    val message = listAppender.list[0].formattedMessage
    assertTrue(message.contains("\\x07"))
    assertFalse(message.contains(controlChar))
  }

  @Test
  fun `field name longer than 64 characters is omitted and the rest of the record is written`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    val longName = "a".repeat(65)

    writer.write(mapOf(longName to 1, "keep" to 2))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
  }

  @Test
  fun `field name starting with a digit is omitted and the rest of the record is written`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("1bad" to 1, "keep" to 2))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
  }

  @Test
  fun `map with a null key does not throw and the rest of the record is written`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    // Kotlin's mapOf disallows a null key; a Java caller can still hand one through a platform type
    val raw = HashMap<String?, Any?>()
    raw[null] = "orphan"
    raw["keep"] = 1
    @Suppress("UNCHECKED_CAST")
    val fields = raw as Map<String, Any?>

    writer.write(fields)

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1L, delegate.written[0]["keep"])
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
    assertTrue(listAppender.list[0].formattedMessage.contains("its name is null"))
  }

  @Test
  fun `adding a field mid-stream opens a second writer and reverting to the original shape reuses the first`() = runTest {
    val delegates = mutableListOf<RecordingDatasetWriter>()
    val metadataCalls = mutableListOf<DatasetMetadata>()
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } answers {
      metadataCalls.add(firstArg<DatasetMetadata>())
      RecordingDatasetWriter().also { delegates.add(it) }
    }
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("a" to 1, "b" to 2))
    writer.write(mapOf("a" to 1, "b" to 2, "c" to 3))
    writer.write(mapOf("a" to 1, "b" to 2))

    assertEquals(2, metadataCalls.size)
    assertNotEquals(metadataCalls[0].id.version, metadataCalls[1].id.version)
    assertEquals(2, delegates[0].written.size)
    assertEquals(1, delegates[1].written.size)
  }

  @Test
  fun `33rd distinct shape drops the record without opening a new writer, and a previously known shape still writes afterwards`() = runTest {
    var openCount = 0
    var totalWrites = 0
    var shapeOpenedCount = 0
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } answers {
      openCount++
      object : DatasetWriter {
        override suspend fun write(record: DatasetRecord) { totalWrites++ }
        override fun close() {}
      }
    }
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy(), onShapeOpened = { shapeOpenedCount++ })

    // 5 optional fields give 2^5 = 32 distinct field-name sets alongside the always-present "base"
    for (i in 0 until 32) {
      val fields = mutableMapOf<String, Any?>("base" to 0L)
      for (bit in 0 until 5) {
        if (((i shr bit) and 1) == 1) fields["f$bit"] = bit.toLong()
      }
      writer.write(fields)
    }
    assertEquals(32, openCount)
    assertEquals(32, totalWrites)
    assertEquals(32, shapeOpenedCount)

    writer.write(mapOf("base" to 0L, "extra" to 1L))

    assertEquals(32, openCount)
    assertEquals(32, totalWrites)
    assertEquals(32, shapeOpenedCount)
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
    assertTrue(listAppender.list[0].formattedMessage.contains("reached the limit"))

    // the very first loop shape (no optional fields) must still be usable after the drop above
    writer.write(mapOf("base" to 0L))

    assertEquals(32, openCount)
    assertEquals(33, totalWrites)
    assertEquals(32, shapeOpenedCount)
    assertEquals(1, listAppender.list.size)
  }

  @Test
  fun `repeating the same unsupported-type omission across two writes logs exactly one WARN`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("keep" to 1, "zlist" to listOf(1, 2, 3)))
    writer.write(mapOf("keep" to 2, "zlist" to listOf(4, 5, 6)))

    assertEquals(2, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(setOf("keep"), delegate.written[1].keys)
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
  }

  @Test
  fun `record with more than 256 valid fields writes the first 256 in sorted order and warns once`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    val fields = (0 until 300).associate { "f%03d".format(it) to it }

    writer.write(fields)

    assertEquals(1, delegate.written.size)
    val expectedKeys = (0 until 256).map { "f%03d".format(it) }
    assertEquals(expectedKeys, delegate.written[0].keys.toList())
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
    assertTrue(listAppender.list[0].formattedMessage.contains("256"))
  }

  @Test
  fun `map with a non-String key does not throw and the rest of the record is written`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    // a Java caller can hand over a raw Map with a non-String key through an unchecked cast
    val raw = HashMap<Any?, Any?>()
    raw[7] = "orphan"
    raw["keep"] = 1
    @Suppress("UNCHECKED_CAST")
    val fields = raw as Map<String, Any?>

    writer.write(fields)

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1L, delegate.written[0]["keep"])
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
    assertTrue(listAppender.list[0].formattedMessage.contains("its name is null"))
  }

  @Test
  fun `many null-field warns do not exhaust the budget for an unsupported-type warn`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    val fields = mutableMapOf<String, Any?>("keep" to 1, "zlist" to listOf(1, 2, 3))
    // "a*" sorts before "keep"/"zlist", so these nulls are processed first and would exhaust a shared budget
    for (i in 0 until 40) fields["a%02d".format(i)] = null

    writer.write(fields)

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    val nullWarns = listAppender.list.count { it.formattedMessage.contains("value is null") }
    val unsupportedWarns = listAppender.list.count { it.formattedMessage.contains("unsupported value type") }
    assertEquals(32, nullWarns)
    assertEquals(1, unsupportedWarns)
    assertEquals(33, listAppender.list.size)
  }

  @Test
  fun `field name containing U+2028 is escaped in the WARN and the raw character does not appear`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    val lineSeparator = 0x2028.toChar()
    val badName = "bad" + lineSeparator + "name"

    writer.write(mapOf(badName to 1, "keep" to 2))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
    val message = listAppender.list[0].formattedMessage
    assertTrue(message.contains("\\u2028"))
    assertFalse(message.contains(lineSeparator))
  }

  @Test
  fun `field name containing a C1 control character is escaped in the WARN and the raw character does not appear`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    val nel = 0x0085.toChar()
    val badName = "bad" + nel + "name"

    writer.write(mapOf(badName to 1, "keep" to 2))

    assertEquals(1, delegate.written.size)
    assertEquals(setOf("keep"), delegate.written[0].keys)
    assertEquals(1, listAppender.list.size)
    assertEquals(Level.WARN, listAppender.list[0].level)
    val message = listAppender.list[0].formattedMessage
    assertTrue(message.contains("\\u0085"))
    assertFalse(message.contains(nel))
  }

  @Test
  fun `fast path and slow path produce identical records including key order for the same shape`() = runTest {
    val (storage, delegate) = recordingStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("userId" to 1, "score" to 0.5f, "tag" to "a"))
    writer.write(mapOf("tag" to "b", "userId" to 2, "score" to 0.75f))

    verify(exactly = 1) { storage.openToWrite(any()) }
    assertEquals(2, delegate.written.size)
    assertEquals(listOf("score", "tag", "userId"), delegate.written[0].keys.toList())
    assertEquals(delegate.written[0].keys.toList(), delegate.written[1].keys.toList())
    assertEquals(2L, delegate.written[1]["userId"])
    assertEquals(0.75, delegate.written[1]["score"])
    assertEquals("b", delegate.written[1]["tag"])
  }

  @Test
  fun `same key set with a changed value type misses the fast path and forks a new shape`() = runTest {
    val delegates = mutableListOf<RecordingDatasetWriter>()
    val metadataCalls = mutableListOf<DatasetMetadata>()
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } answers {
      metadataCalls.add(firstArg<DatasetMetadata>())
      RecordingDatasetWriter().also { delegates.add(it) }
    }
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("userId" to 1, "score" to 0.5))
    writer.write(mapOf("userId" to 1, "score" to "0.5"))

    assertEquals(2, metadataCalls.size)
    assertNotEquals(metadataCalls[0].id.version, metadataCalls[1].id.version)
    assertEquals(1, delegates[0].written.size)
    assertEquals(1, delegates[1].written.size)
    assertEquals(0.5, delegates[0].written[0]["score"])
    assertEquals("0.5", delegates[1].written[0]["score"])
  }

  @Test
  fun `a case-insensitive map with differently-cased keys misses the fast path and stores the map's actual key`() = runTest {
    val delegates = mutableListOf<RecordingDatasetWriter>()
    val metadataCalls = mutableListOf<DatasetMetadata>()
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } answers {
      metadataCalls.add(firstArg<DatasetMetadata>())
      RecordingDatasetWriter().also { delegates.add(it) }
    }
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("Foo" to 1))
    val caseInsensitive = TreeMap<String, Any?>(String.CASE_INSENSITIVE_ORDER)
    caseInsensitive["foo"] = 2
    writer.write(caseInsensitive)

    assertEquals(2, metadataCalls.size)
    assertNotEquals(metadataCalls[0].id.version, metadataCalls[1].id.version)
    assertEquals(setOf("foo"), metadataCalls[1].fields.keys)
    assertEquals(1, delegates[0].written.size)
    assertEquals(1, delegates[1].written.size)
    assertEquals(setOf("foo"), delegates[1].written[0].keys)
    assertEquals(2L, delegates[1].written[0]["foo"])
  }

  @Test
  fun `non-PascalCase dataset name throws from the constructor`() {
    val storage = mockk<DatasetStorage>(relaxed = true)

    assertFailsWith<IllegalArgumentException> {
      DynamicDatasetWriterImpl("clicks", storage, RetentionPolicy())
    }
  }

  @Test
  fun `write after close throws IllegalStateException naming the writer`() = runTest {
    val (storage, _) = mockStorage()
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    writer.close()

    val ex = assertFailsWith<IllegalStateException> {
      writer.write(mapOf("a" to 1))
    }

    assertTrue(ex.message.orEmpty().contains("Dynamic dataset writer"))
    assertTrue(ex.message.orEmpty().contains("Clicks"))
    verify(exactly = 0) { storage.openToWrite(any()) }
  }

  @Test
  fun `close closes every delegate even when one throws and rethrows the first failure with the rest suppressed`() = runTest {
    val failure1 = RuntimeException("boom1")
    val failure2 = RuntimeException("boom2")
    val closedFlags = BooleanArray(3)
    var callIndex = 0
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } answers {
      val index = callIndex++
      object : DatasetWriter {
        override suspend fun write(record: DatasetRecord) {}
        override fun close() {
          closedFlags[index] = true
          when (index) {
            0 -> throw failure1
            1 -> throw failure2
            else -> {}
          }
        }
      }
    }
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())
    writer.write(mapOf("a" to 1))
    writer.write(mapOf("b" to 1))
    writer.write(mapOf("c" to 1))

    // HashMap iteration order is unspecified, so assert set membership, not which delegate is "first"
    val thrown = assertFailsWith<RuntimeException> { writer.close() }

    assertTrue(closedFlags.all { it })
    val allThrown = setOf(thrown) + thrown.suppressed.toSet()
    assertEquals(setOf(failure1, failure2), allThrown)
  }

  @Test
  fun `onShapeOpened fires once per new shape and not for an already-known shape`() = runTest {
    var shapeOpenedCount = 0
    val storage = mockk<DatasetStorage>(relaxed = true)
    every { storage.openToWrite(any()) } returns mockk<DatasetWriter>(relaxed = true)
    val writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy(), onShapeOpened = { shapeOpenedCount++ })

    writer.write(mapOf("a" to 1))
    assertEquals(1, shapeOpenedCount)

    writer.write(mapOf("a" to 2))
    assertEquals(1, shapeOpenedCount)

    writer.write(mapOf("a" to 3, "b" to 4))
    assertEquals(2, shapeOpenedCount)

    writer.write(mapOf("a" to 5))
    assertEquals(2, shapeOpenedCount)
  }
  @Test
  fun `a shape opened after close started is closed instead of leaked`() = runTest {
    val opened = mutableListOf<TrackingWriter>()
    val storage = mockk<DatasetStorage>(relaxed = true)
    lateinit var writer: DynamicDatasetWriterImpl
    every { storage.openToWrite(any()) } answers {
      TrackingWriter().also {
        opened.add(it)
        // stand in for close() landing while resolveShape is inside openToWrite
        if (opened.size == 2) writer.close()
      }
    }
    writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    writer.write(mapOf("a" to 1L))
    assertFailsWith<IllegalStateException> { writer.write(mapOf("a" to 1L, "b" to 2L)) }

    assertEquals(2, opened.size)
    assertTrue(opened.all { it.closed }, "every opened delegate must be closed, including the raced one")
  }

  @Test
  fun `a write that loses the race to close reports the writer, not the storage layer`() = runTest {
    val storage = mockk<DatasetStorage>(relaxed = true)
    lateinit var writer: DynamicDatasetWriterImpl
    val delegate = object : DatasetWriter {
      override suspend fun write(record: DatasetRecord) {
        writer.close()
        throw IllegalStateException("Dataset writer for '/some/queue/path' is closed")
      }

      override fun close() {}
    }
    every { storage.openToWrite(any()) } returns delegate
    writer = DynamicDatasetWriterImpl("Clicks", storage, RetentionPolicy())

    val ex = assertFailsWith<IllegalStateException> { writer.write(mapOf("a" to 1L)) }

    assertTrue(ex.message.orEmpty().contains("Dynamic dataset writer for 'Clicks'"))
    assertTrue(ex.message.orEmpty().contains("closed during a write"))
    assertTrue(ex.cause?.message.orEmpty().contains("/some/queue/path"), "the storage error is kept as the cause")
  }

  private class TrackingWriter : DatasetWriter {
    var closed = false
    override suspend fun write(record: DatasetRecord) {}
    override fun close() {
      closed = true
    }
  }

}
