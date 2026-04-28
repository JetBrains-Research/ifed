package org.jetbrains.ifed.dataset.common

import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import kotlin.math.min

/**
 * Wraps a [DatasetReader] to limit it to the last [cap] records (Unix `tail` semantics).
 * Reports a clamped [count] so consumers can pre-allocate correctly.
 */
class CappedDatasetReader(
  private val underlying: DatasetReader,
  private val cap: Int,
) : DatasetReader {
  override suspend fun count(): Long = min(underlying.count(), cap.toLong())
  override suspend fun iterate(): Sequence<DatasetRecord> = underlying.iterate().tail(cap)
  override fun close() = underlying.close()
}
