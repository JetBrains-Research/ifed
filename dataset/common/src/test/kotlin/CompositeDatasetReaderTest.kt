package org.jetbrains.ifed.dataset.common

import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame

class CompositeDatasetReaderTest {
  @Test
  fun `close failures do not leak subsequent readers`() {
    val closed = mutableListOf<Int>()
    val failure = IllegalStateException("close failed")
    fun reader(index: Int) = object : DatasetReader {
      override suspend fun count() = 0L
      override suspend fun iterate() = emptySequence<DatasetRecord>()
      override fun close() { closed.add(index); if (index == 1) throw failure }
    }
    val composite = CompositeDatasetReader(listOf(reader(1), reader(2), reader(3)))
    assertSame(failure, assertFailsWith<IllegalStateException> { composite.close() })
    assertEquals(listOf(1, 2, 3), closed)
  }
}
