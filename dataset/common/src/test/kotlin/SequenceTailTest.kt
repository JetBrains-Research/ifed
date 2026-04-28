package org.jetbrains.ifed.dataset.common

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertContentEquals

class SequenceTailTest {

  @Test
  fun `empty source returns empty sequence`() {
    val result = emptySequence<Int>().tail(5).toList()
    assertEquals(emptyList(), result)
  }

  @Test
  fun `source smaller than n returns full source in original order`() {
    val result = sequenceOf(10, 20, 30).tail(10).toList()
    assertEquals(listOf(10, 20, 30), result)
  }

  @Test
  fun `source size equals n returns full source`() {
    val result = sequenceOf(1, 2, 3, 4, 5).tail(5).toList()
    assertEquals(listOf(1, 2, 3, 4, 5), result)
  }

  @Test
  fun `source size greater than n returns last n elements in original order`() {
    val result = sequenceOf(1, 2, 3, 4, 5, 6, 7, 8, 9, 10).tail(3).toList()
    assertEquals(listOf(8, 9, 10), result)
  }

  @Test
  fun `n equals zero returns empty sequence`() {
    val result = sequenceOf(1, 2, 3).tail(0).toList()
    assertEquals(emptyList(), result)
  }

  @Test
  fun `n negative returns empty sequence`() {
    val result = sequenceOf(1, 2, 3).tail(-1).toList()
    assertEquals(emptyList(), result)
  }

  @Test
  fun `n equals large negative returns empty sequence`() {
    val result = sequenceOf(1, 2, 3).tail(-100).toList()
    assertEquals(emptyList(), result)
  }

  @Test
  fun `single element source with n equal to 1 returns that element`() {
    val result = sequenceOf(42).tail(1).toList()
    assertEquals(listOf(42), result)
  }

  @Test
  fun `single element source with n greater than 1 returns full source`() {
    val result = sequenceOf(42).tail(5).toList()
    assertEquals(listOf(42), result)
  }

  @Test
  fun `laziness - source is not iterated until resulting sequence is consumed`() {
    var iterated = false
    val source = sequence {
      iterated = true
      yield(1)
      yield(2)
      yield(3)
    }

    val tailed = source.tail(2)
    // At this point, source should not have been iterated yet
    assertEquals(false, iterated, "source must not be iterated before the resulting sequence is consumed")

    // Now consume the resulting sequence
    tailed.toList()
    assertEquals(true, iterated, "source must be iterated after the resulting sequence is consumed")
  }

  @Test
  fun `tail of tail chains correctly`() {
    // tail(5).tail(3) on a 10-element source should return last 3 of last 5
    val source = (1..10).asSequence()
    val result = source.tail(5).tail(3).toList()
    // Last 5 are [6,7,8,9,10]; last 3 of those are [8,9,10]
    assertEquals(listOf(8, 9, 10), result)
  }

  @Test
  fun `large source returns exactly last n elements`() {
    val n = 100
    val size = 100_000
    val source = (1..size).asSequence()
    val result = source.tail(n).toList()
    assertEquals(n, result.size)
    assertEquals((size - n + 1..size).toList(), result)
  }

  @Test
  fun `result preserves original element order`() {
    // Verify the last-n are in the same order they appeared in the source
    val source = sequenceOf("a", "b", "c", "d", "e")
    val result = source.tail(3).toList()
    assertContentEquals(listOf("c", "d", "e"), result)
  }
}
