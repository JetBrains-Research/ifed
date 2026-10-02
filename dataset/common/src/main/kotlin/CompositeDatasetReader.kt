package org.jetbrains.ifed.dataset.common

import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.common.std.closeAll

class CompositeDatasetReader(private val readers: List<DatasetReader>) : DatasetReader {
  override suspend fun count(): Long = readers.sumOf { it.count() }
  override suspend fun iterate() = readers.map { it.iterate() }.asSequence().flatMap { it }
  override fun close() = readers.closeAll()
}
