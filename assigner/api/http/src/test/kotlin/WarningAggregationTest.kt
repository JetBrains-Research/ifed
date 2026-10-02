package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.engine.api.common.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class WarningAggregationTest {
  @Test
  fun `large fleets share bounded warning groups`() {
    fun warning(name: String) = ExecutionWarning(WarningReason.MPS_PRECISION_REDUCED,
      ExecutionStage.TRAINING, DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, name))
    val common = warning("features")
    val grouped = mergeWarningCounts(List(2000) { WarningCount(common, 1) })
    assertEquals(listOf(WarningCount(common, 2000)), grouped)
    val many = mergeWarningCounts((0..100).map { WarningCount(warning("field$it"), 1) })
    assertEquals(64, many.size)
    assertEquals(101, many.sumOf { it.count })
    assertTrue(many.any { it.warning.reason == WarningReason.DIAGNOSTICS_TRUNCATED })
    assertEquals(many, mergeWarningCounts(many))
  }
}
