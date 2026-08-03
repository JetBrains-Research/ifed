package org.jetbrains.ifed.tool

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

// Pure unit tests for the decideAbort event -> action function. No signals, no stdin, no exitProcess.
class DecideAbortTest {

  @Test
  fun `ConfirmYes to CANCEL`() {
    assertEquals(AbortAction.CANCEL, decideAbort(AbortEvent.ConfirmYes))
  }

  // Declining the abort leaves the remote task alone but still stops the local wait,
  // so it is indistinguishable from pressing Ctrl+C a second time.
  @Test
  fun `ConfirmNo to EXIT_LOCAL`() {
    assertEquals(AbortAction.EXIT_LOCAL, decideAbort(AbortEvent.ConfirmNo))
  }

  @Test
  fun `CtrlC to EXIT_LOCAL`() {
    assertEquals(AbortAction.EXIT_LOCAL, decideAbort(AbortEvent.CtrlC))
  }

  @Test
  fun `only an explicit yes cancels the remote task`() {
    val cancelling = AbortEvent::class.sealedSubclasses.mapNotNull { it.objectInstance }
      .filter { decideAbort(it) == AbortAction.CANCEL }
    assertEquals(listOf<AbortEvent>(AbortEvent.ConfirmYes), cancelling)
  }
}
