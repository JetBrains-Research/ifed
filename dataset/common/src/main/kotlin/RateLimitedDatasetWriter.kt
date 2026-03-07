package org.jetbrains.ifed.dataset.common

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.jetbrains.ifed.dataset.api.DatasetWriter
import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.slf4j.LoggerFactory

class RateLimitedDatasetWriter(
  private val delegate: DatasetWriter,
  private val maxWriteRpm: Long,
  private val nanoTimeProvider: () -> Long = System::nanoTime,
) : DatasetWriter {
  companion object {
    private val log = LoggerFactory.getLogger(RateLimitedDatasetWriter::class.java)
    internal const val WINDOW_NANOS = 60_000_000_000L // 60 seconds

    fun wrap(delegate: DatasetWriter, retention: RetentionPolicy): DatasetWriter {
      val maxWriteRpm = retention.maxWriteRpm ?: return delegate
      return RateLimitedDatasetWriter(delegate, maxWriteRpm)
    }
  }

  init {
    require(maxWriteRpm > 0) { "maxWriteRpm must be positive, got $maxWriteRpm" }
  }

  private val mutex = Mutex()
  private var windowStartNanos = 0L
  private var windowCount = 0L
  private var windowLimitReached = false

  override suspend fun write(record: DatasetRecord) {
    val shouldWrite = mutex.withLock {
      val now = nanoTimeProvider()
      if (now - windowStartNanos >= WINDOW_NANOS) {
        windowStartNanos = now
        windowCount = 0
        windowLimitReached = false
      }
      if (windowCount >= maxWriteRpm) {
        if (!windowLimitReached) {
          log.warn("Rate limit exceeded ({} writes/min), skipping records until next window", maxWriteRpm)
          windowLimitReached = true
        }
        false
      } else {
        windowCount++
        true
      }
    }
    if (shouldWrite) {
      delegate.write(record)
    }
  }

  override fun close() {
    delegate.close()
  }
}
