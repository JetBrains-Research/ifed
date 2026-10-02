package org.jetbrains.ifed.engine.api.common

import org.junit.jupiter.api.Test
import kotlin.test.*

class ExecutionWarningTest {
  @Test
  fun `warnings deduplicate cap and discard private names`() {
    val collector = WarningCollector()
    fun warning(name: String) = ExecutionWarning(WarningReason.MPS_PRECISION_REDUCED, ExecutionStage.TRAINING,
      DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, name))
    repeat(5) { collector.add(warning("x")) }
    collector.add(warning("private text /value"))
    assertEquals(1, collector.snapshot().size)
    repeat(100) { collector.add(warning("field$it")) }
    val warnings = collector.snapshot()
    assertEquals(64, warnings.size)
    assertEquals(WarningReason.DIAGNOSTICS_TRUNCATED, warnings.last().reason)
    assertEquals(warnings, decodeWarnings(encodeWarnings(warnings)))
    assertTrue(WarningCollector().snapshot().isEmpty())
  }
}
