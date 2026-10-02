package org.jetbrains.ifed.tool

import org.jetbrains.ifed.assigner.api.http.FailureCount
import org.jetbrains.ifed.assigner.api.http.mergeFailureCounts
import org.jetbrains.ifed.engine.api.common.*
import org.junit.jupiter.api.Test
import kotlin.test.*

class FailureContextDisplayTest {
  @Test
  fun `variations are rendered as examples beneath a single diagnostic`() {
    val reports = (1L..100).map { rows ->
      FailureCount.report(FailureReason.SOURCE_ROW_COUNT_MISMATCH, ExecutionStage.SOURCE_PREPARATION,
        FailureContext(SourceLocation("plan.py", "source", 42), listOf(FieldObservation(
          DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, "x"), null, TensorDescription(DiagnosticType.FLOAT32, listOf(rows, 4))))))
    }
    val text = diagnosticLines(mergeFailureCounts(reports)).joinToString("\n")
    assertEquals(1, Regex("SOURCE_ROW_COUNT_MISMATCH").findAll(text).count())
    assertTrue(text.contains("SOURCE_ROW_COUNT_MISMATCH: 100"))
    assertTrue(text.contains("plan.py:42"))
    assertTrue(text.contains("source[\"x\"]"))
    assertTrue(text.contains("float32["))
    assertEquals(3, Regex("Example ").findAll(text).count())
    assertTrue(text.contains("Other variations: 97"))
  }
}
