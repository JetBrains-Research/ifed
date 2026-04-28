package org.jetbrains.ifed.dataset.common

import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.dataset.api.DatasetReader
import org.jetbrains.ifed.dataset.api.DatasetRecord
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Simple in-memory [DatasetReader] backed by a fixed list of records.
 */
private class ListDatasetReader(
  private val records: List<DatasetRecord>,
) : DatasetReader {
  var closeCalled = false

  override suspend fun count() = records.size.toLong()
  override suspend fun iterate() = records.asSequence()
  override fun close() { closeCalled = true }
}

class CappedDatasetReaderTest {

  private fun recordsOf(vararg values: Int) =
    values.map { DatasetRecord(mapOf("v" to it)) }

  // ---------------------------------------------------------------------------
  // count()
  // ---------------------------------------------------------------------------

  @Test
  fun `count returns cap when underlying has more records`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2, 3, 4, 5))
    val capped = CappedDatasetReader(underlying, cap = 3)
    assertEquals(3L, capped.count())
  }

  @Test
  fun `count returns underlying count when underlying has fewer records than cap`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2))
    val capped = CappedDatasetReader(underlying, cap = 10)
    assertEquals(2L, capped.count())
  }

  @Test
  fun `count returns underlying count when counts are equal`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2, 3))
    val capped = CappedDatasetReader(underlying, cap = 3)
    assertEquals(3L, capped.count())
  }

  @Test
  fun `count returns zero when underlying is empty`() = runTest {
    val underlying = ListDatasetReader(emptyList())
    val capped = CappedDatasetReader(underlying, cap = 5)
    assertEquals(0L, capped.count())
  }

  @Test
  fun `count returns zero when cap is zero`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2, 3))
    val capped = CappedDatasetReader(underlying, cap = 0)
    assertEquals(0L, capped.count())
  }

  // ---------------------------------------------------------------------------
  // iterate()
  // ---------------------------------------------------------------------------

  @Test
  fun `iterate returns last cap records when underlying has more`() = runTest {
    val underlying = ListDatasetReader(recordsOf(10, 20, 30, 40, 50))
    val capped = CappedDatasetReader(underlying, cap = 3)
    val result = capped.iterate().map { it.fields["v"] }.toList()
    assertEquals(listOf(30, 40, 50), result)
  }

  @Test
  fun `iterate returns all records when underlying has fewer than cap`() = runTest {
    val underlying = ListDatasetReader(recordsOf(10, 20))
    val capped = CappedDatasetReader(underlying, cap = 10)
    val result = capped.iterate().map { it.fields["v"] }.toList()
    assertEquals(listOf(10, 20), result)
  }

  @Test
  fun `iterate returns all records when counts are equal to cap`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2, 3))
    val capped = CappedDatasetReader(underlying, cap = 3)
    val result = capped.iterate().map { it.fields["v"] }.toList()
    assertEquals(listOf(1, 2, 3), result)
  }

  @Test
  fun `iterate returns empty sequence when underlying is empty`() = runTest {
    val underlying = ListDatasetReader(emptyList())
    val capped = CappedDatasetReader(underlying, cap = 5)
    assertEquals(emptyList<Any>(), capped.iterate().toList())
  }

  @Test
  fun `iterate returns empty sequence when cap is zero`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2, 3))
    val capped = CappedDatasetReader(underlying, cap = 0)
    assertEquals(emptyList<Any>(), capped.iterate().toList())
  }

  @Test
  fun `iterate preserves record order`() = runTest {
    val underlying = ListDatasetReader(recordsOf(100, 200, 300, 400, 500))
    val capped = CappedDatasetReader(underlying, cap = 2)
    val result = capped.iterate().map { it.fields["v"] }.toList()
    assertEquals(listOf(400, 500), result)
  }

  // ---------------------------------------------------------------------------
  // close() delegation
  // ---------------------------------------------------------------------------

  @Test
  fun `close delegates to underlying reader`() {
    val underlying = ListDatasetReader(recordsOf(1, 2, 3))
    val capped = CappedDatasetReader(underlying, cap = 2)

    assertFalse(underlying.closeCalled, "underlying should not be closed before capped.close()")
    capped.close()
    assertTrue(underlying.closeCalled, "underlying must be closed when capped.close() is called")
  }

  // ---------------------------------------------------------------------------
  // count() / iterate() consistency
  // ---------------------------------------------------------------------------

  @Test
  fun `count and iterate agree when underlying is larger than cap`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2, 3, 4, 5, 6, 7))
    val capped = CappedDatasetReader(underlying, cap = 4)
    assertEquals(capped.count(), capped.iterate().count().toLong())
  }

  @Test
  fun `count and iterate agree when underlying is smaller than cap`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2))
    val capped = CappedDatasetReader(underlying, cap = 100)
    assertEquals(capped.count(), capped.iterate().count().toLong())
  }

  // ---------------------------------------------------------------------------
  // Composition with CompositeDatasetReader
  // ---------------------------------------------------------------------------

  @Test
  fun `capped composite reader counts correctly`() = runTest {
    val r1 = ListDatasetReader(recordsOf(1, 2, 3))
    val r2 = ListDatasetReader(recordsOf(4, 5, 6))
    val composite = CompositeDatasetReader(listOf(r1, r2))
    val capped = CappedDatasetReader(composite, cap = 4)

    assertEquals(4L, capped.count())
    val result = capped.iterate().map { it.fields["v"] }.toList()
    assertEquals(listOf(3, 4, 5, 6), result)
  }

  @Test
  fun `capped on top of capped clamps to the tighter bound`() = runTest {
    val underlying = ListDatasetReader(recordsOf(1, 2, 3, 4, 5, 6, 7, 8))
    val outer = CappedDatasetReader(CappedDatasetReader(underlying, cap = 5), cap = 3)
    assertEquals(3L, outer.count())
    val result = outer.iterate().map { it.fields["v"] }.toList()
    assertEquals(listOf(6, 7, 8), result)
  }
}
