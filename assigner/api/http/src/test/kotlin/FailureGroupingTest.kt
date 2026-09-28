package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.engine.api.common.*
import org.junit.jupiter.api.Test
import kotlin.random.Random
import kotlin.test.*

class FailureGroupingTest {
  private fun report(rows: Long, name: String = "x", line: Int = 10, dtype: DiagnosticType = DiagnosticType.FLOAT32): FailureCount =
    FailureCount.report(FailureReason.SOURCE_ROW_COUNT_MISMATCH, ExecutionStage.SOURCE_PREPARATION,
      FailureContext(SourceLocation("plan.py", "source", line), listOf(FieldObservation(
        DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, name), null, TensorDescription(dtype, listOf(rows, 4))))))

  @Test
  fun `shapes and types vary within one group with exact representative counts`() {
    val reports = (1L..150).flatMap { rows -> List(2) { report(rows) } } + report(1, dtype = DiagnosticType.INT64)
    val group = mergeFailureCounts(reports).single()
    assertEquals(301, group.count)
    assertEquals(3, group.examples!!.size)
    for (example in group.examples) {
      assertEquals(reports.count { it.examples!!.single().fields == example.fields }, example.count)
    }
    assertEquals(group.count, group.examples.sumOf { it.count } + group.otherCount!!)
  }

  @Test
  fun `pruned examples merge identically across permutations and iteration boundaries`() {
    val reports = (1L..200).flatMap { rows -> List((rows % 7 + 1).toInt()) { report(rows) } }
    val expected = mergeFailureCounts(reports)
    repeat(10) { seed ->
      val shuffled = reports.shuffled(Random(seed))
      assertEquals(expected, mergeFailureCounts(shuffled))
      assertEquals(expected, mergeFailureCounts(shuffled.chunked(13).flatMap(::mergeFailureCounts)))
      assertEquals(expected, shuffled.fold(emptyList()) { acc: List<FailureCount>, next -> mergeFailureCounts(acc + next) })
    }
  }

  @Test
  fun `field and location changes form separate groups while overflow preserves totals`() {
    assertEquals(3, mergeFailureCounts(listOf(report(1), report(2), report(1, name = "y"), report(1, line = 11))).size)
    val reports = (1L..100).flatMap { n -> List(3) { report(n, name = "field$n") } }
    val expected = mergeFailureCounts(reports)
    assertEquals(65, expected.size)
    assertEquals(108, expected.single { it.overflow == true }.count)
    assertEquals(300, expected.sumOf { it.count })
    repeat(10) { seed ->
      assertEquals(expected, mergeFailureCounts(reports.shuffled(Random(seed)).chunked(73).flatMap(::mergeFailureCounts)))
    }
  }

  @Test
  fun `field order is canonical and historical summaries retain counts`() {
    val a = report(1).examples!!.single().fields.single()
    val b = a.copy(field = a.field.copy(name = "y"))
    val one = FailureCount.report(FailureReason.SOURCE_ROW_COUNT_MISMATCH, ExecutionStage.SOURCE_PREPARATION, FailureContext(null, listOf(a, b)))
    val two = FailureCount.report(one.reason, one.stage, FailureContext(null, listOf(b, a)))
    assertEquals(2, mergeFailureCounts(listOf(one, two)).single().examples!!.single().count)
    val old = FailureCount(one.reason, one.stage, 9)
    assertEquals(9, mergeFailureCounts(listOf(old)).single().count)
  }
}
