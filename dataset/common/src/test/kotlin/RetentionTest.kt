package org.jetbrains.ifed.dataset.common

import org.jetbrains.ifed.dataset.api.RetentionPolicy
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours

class RetentionTest {

  private val global = RetentionPolicy(maxSizeBytes = 1_000_000, maxAge = 30.days, maxWriteRpm = 6000)

  @Test
  fun `a set field wins over the global`() {
    val merged = RetentionPolicy(maxAge = 7.days).inheriting(global)
    assertEquals(7.days, merged.maxAge)
  }

  @Test
  fun `null fields inherit the global`() {
    val merged = RetentionPolicy(maxAge = 7.days).inheriting(global)
    assertEquals(1_000_000, merged.maxSizeBytes)
    assertEquals(6000, merged.maxWriteRpm)
  }

  @Test
  fun `every field can be overridden at once`() {
    val merged = RetentionPolicy(maxSizeBytes = 42, maxAge = 1.hours, maxWriteRpm = 10).inheriting(global)
    assertEquals(RetentionPolicy(maxSizeBytes = 42, maxAge = 1.hours, maxWriteRpm = 10), merged)
  }

  @Test
  fun `an empty override yields the global unchanged`() {
    assertEquals(global, RetentionPolicy().inheriting(global))
  }

  @Test
  fun `an unbounded global leaves unset fields unbounded`() {
    val merged = RetentionPolicy(maxAge = 7.days).inheriting(RetentionPolicy())
    assertEquals(7.days, merged.maxAge)
    assertNull(merged.maxSizeBytes)
    assertNull(merged.maxWriteRpm)
  }
}
