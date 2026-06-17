package org.jetbrains.ifed.tool

import org.jetbrains.ifed.driver.api.http.IterationMetrics
import org.jetbrains.ifed.driver.api.http.TaskMetrics
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class RenderMetricsLinesTest {

  private fun metrics(vararg pairs: Pair<Long, Map<String, Double>>): TaskMetrics =
    TaskMetrics(pairs.map { (i, m) -> IterationMetrics(i, m) })

  // ── empty ────────────────────────────────────────────────────────────────

  @Test
  fun `empty TaskMetrics returns empty list`() {
    val lines = renderMetricsLines(TaskMetrics(emptyList()))
    assertTrue(lines.isEmpty())
  }

  // ── single iteration, no previous ────────────────────────────────────────

  @Test
  fun `single iteration renders bare name colon value without brackets`() {
    val lines = renderMetricsLines(metrics(1L to mapOf("loss" to 38.2)))
    assertEquals(1, lines.size)
    assertEquals("loss: 38.2", lines[0])
  }

  // ── diff rendering ───────────────────────────────────────────────────────

  @Test
  fun `decreasing metric renders negative diff`() {
    val lines = renderMetricsLines(
      metrics(
        1L to mapOf("loss" to 38.2),
        2L to mapOf("loss" to 37.7),
      )
    )
    assertEquals(1, lines.size)
    assertEquals("loss: 37.7 (-0.5)", lines[0])
  }

  @Test
  fun `increasing metric renders positive diff`() {
    val lines = renderMetricsLines(
      metrics(
        1L to mapOf("acc" to 0.7),
        2L to mapOf("acc" to 0.8),
      )
    )
    assertEquals(1, lines.size)
    assertEquals("acc: 0.8 (+0.1)", lines[0])
  }

  @Test
  fun `zero diff renders plus sign`() {
    val lines = renderMetricsLines(
      metrics(
        1L to mapOf("loss" to 1.0),
        2L to mapOf("loss" to 1.0),
      )
    )
    assertEquals(1, lines.size)
    assertEquals("loss: 1 (+0)", lines[0])
  }

  // ── key present only in latest iteration ─────────────────────────────────

  @Test
  fun `key absent from previous iteration renders bare without bracket`() {
    val lines = renderMetricsLines(
      metrics(
        1L to mapOf("loss" to 1.0),
        2L to mapOf("loss" to 0.9, "acc" to 0.85),
      )
    )
    val accLine = lines.first { it.startsWith("acc:") }
    assertEquals("acc: 0.85", accLine)
  }

  // ── multiple keys are sorted alphabetically ───────────────────────────────

  @Test
  fun `multiple metrics are sorted by name`() {
    val lines = renderMetricsLines(metrics(1L to mapOf("z" to 1.0, "a" to 2.0, "m" to 3.0)))
    assertEquals(listOf("a: 2", "m: 3", "z: 1"), lines)
  }

  // ── number formatting ─────────────────────────────────────────────────────

  @Test
  fun `trailing zeros are trimmed from decimal`() {
    val lines = renderMetricsLines(metrics(1L to mapOf("v" to 1.5000)))
    assertEquals("v: 1.5", lines[0])
  }

  @Test
  fun `integer value has no decimal point`() {
    val lines = renderMetricsLines(metrics(1L to mapOf("n" to 5.0)))
    assertEquals("n: 5", lines[0])
  }

  @Test
  fun `small value uses scientific notation`() {
    val lines = renderMetricsLines(metrics(1L to mapOf("eps" to 1e-5)))
    assertTrue(lines[0].contains("e") || lines[0].contains("E"),
      "Expected sci notation for 1e-5, got: ${lines[0]}")
  }

  // ── uses latest iteration regardless of insertion order ──────────────────

  @Test
  fun `latest iteration is used even when perIteration is unsorted`() {
    val lines = renderMetricsLines(
      metrics(
        3L to mapOf("loss" to 0.1),
        1L to mapOf("loss" to 0.5),
        2L to mapOf("loss" to 0.3),
      )
    )
    // latest = iteration 3, previous = iteration 2
    assertEquals("loss: 0.1 (-0.2)", lines[0])
  }

  // ── diff value formatting ─────────────────────────────────────────────────

  @Test
  fun `diff trailing zeros are trimmed`() {
    val lines = renderMetricsLines(
      metrics(
        1L to mapOf("v" to 2.0),
        2L to mapOf("v" to 3.5),
      )
    )
    assertEquals("v: 3.5 (+1.5)", lines[0])
  }
}
