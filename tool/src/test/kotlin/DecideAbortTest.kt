package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

// Pure unit tests for the decideAbort event -> action function. No signals, no stdin, no exitProcess.
class DecideAbortTest {

  @Test
  fun `ConfirmYes to CANCEL`() {
    assertEquals(AbortAction.CANCEL, decideAbort(AbortEvent.ConfirmYes))
  }

  @Test
  fun `ConfirmNo to RESUME`() {
    assertEquals(AbortAction.RESUME, decideAbort(AbortEvent.ConfirmNo))
  }

  @Test
  fun `CtrlC to EXIT_LOCAL`() {
    assertEquals(AbortAction.EXIT_LOCAL, decideAbort(AbortEvent.CtrlC))
  }
}
