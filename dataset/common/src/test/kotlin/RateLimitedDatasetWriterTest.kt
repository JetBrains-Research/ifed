package org.jetbrains.ifed.dataset.common

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetWriter
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

@Tag("unit")
class RateLimitedDatasetWriterTest {

  private val sampleRecord = DatasetRecord(mapOf("key" to "value"))

  private class FakeDatasetWriter : DatasetWriter {
    val written = mutableListOf<DatasetRecord>()
    var closed = false

    override suspend fun write(record: DatasetRecord) {
      written.add(record)
    }

    override fun close() {
      closed = true
    }
  }

  @Test
  fun `wrap returns delegate when maxWriteRpm is null`() {
    val delegate = FakeDatasetWriter()
    val retention = RetentionPolicy(maxWriteRpm = null)

    val result = RateLimitedDatasetWriter.wrap(delegate, retention)

    assertSame(delegate, result)
  }

  @Test
  fun `wrap returns decorator when maxWriteRpm is set`() {
    val delegate = FakeDatasetWriter()
    val retention = RetentionPolicy(maxWriteRpm = 10L)

    val result = RateLimitedDatasetWriter.wrap(delegate, retention)

    assertTrue(result is RateLimitedDatasetWriter)
  }

  @Test
  fun `wrap rejects zero maxWriteRpm`() {
    val delegate = FakeDatasetWriter()
    assertThrows<IllegalArgumentException> {
      RateLimitedDatasetWriter.wrap(delegate, RetentionPolicy(maxWriteRpm = 0))
    }
  }

  @Test
  fun `wrap rejects negative maxWriteRpm`() {
    val delegate = FakeDatasetWriter()
    assertThrows<IllegalArgumentException> {
      RateLimitedDatasetWriter.wrap(delegate, RetentionPolicy(maxWriteRpm = -1))
    }
  }

  @Test
  fun `allows writes within rate limit`() = runTest {
    val delegate = FakeDatasetWriter()
    val maxWriteRpm = 5L
    val now = 0L
    val writer = RateLimitedDatasetWriter(delegate, maxWriteRpm, nanoTimeProvider = { now })

    repeat(maxWriteRpm.toInt()) {
      writer.write(sampleRecord)
    }

    assertEquals(maxWriteRpm.toInt(), delegate.written.size)
  }

  @Test
  fun `skips writes exceeding rate limit`() = runTest {
    val delegate = FakeDatasetWriter()
    val maxWriteRpm = 3L
    val now = 0L
    val writer = RateLimitedDatasetWriter(delegate, maxWriteRpm, nanoTimeProvider = { now })

    repeat(5) {
      writer.write(sampleRecord)
    }

    assertEquals(maxWriteRpm.toInt(), delegate.written.size)
  }

  @Test
  fun `resets count after window expires`() = runTest {
    val delegate = FakeDatasetWriter()
    val maxWriteRpm = 2L
    var now = 0L
    val writer = RateLimitedDatasetWriter(delegate, maxWriteRpm, nanoTimeProvider = { now })

    // Fill the first window
    repeat(maxWriteRpm.toInt()) {
      writer.write(sampleRecord)
    }
    // One writing more that should be rate-limited
    writer.write(sampleRecord)

    assertEquals(maxWriteRpm.toInt(), delegate.written.size)

    // Advance time past the 60-second window
    now = RateLimitedDatasetWriter.WINDOW_NANOS + 1

    // Writes in the new window should succeed again
    repeat(maxWriteRpm.toInt()) {
      writer.write(sampleRecord)
    }

    assertEquals(maxWriteRpm.toInt() * 2, delegate.written.size)
  }

  @Test
  fun `close delegates to underlying writer`() {
    val delegate = FakeDatasetWriter()
    val writer = RateLimitedDatasetWriter(delegate, maxWriteRpm = 10L)

    assertFalse(delegate.closed)
    writer.close()
    assertTrue(delegate.closed)
  }
}
