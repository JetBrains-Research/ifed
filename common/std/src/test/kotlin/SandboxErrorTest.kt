package org.jetbrains.ifed.common.std

import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.Test

class SandboxErrorTest {

  @Test
  fun `parse splits on the first colon and keeps the rest of the message verbatim`() {
    val ex = RuntimeException("Worker execution failed: ValueError: bad plan: missing param at plan.py:12")
    val inner = SandboxError.parse(ex)
    assertEquals(SandboxError.Inner("ValueError", "bad plan: missing param at plan.py:12"), inner)
  }

  @Test
  fun `parse returns null without the worker execution failed prefix`() {
    assertNull(SandboxError.parse(RuntimeException("some other message")))
  }

  @Test
  fun `parse returns null when the inner message has no colon separator`() {
    assertNull(SandboxError.parse(RuntimeException("Worker execution failed: execution error")))
  }

  @Test
  fun `parse returns null for a null message`() {
    assertNull(SandboxError.parse(RuntimeException()))
  }

  @Test
  fun `parse returns null for a subclass of RuntimeException, exact-type by design`() {
    val ex = CustomRuntimeException("Worker execution failed: ValueError: bad plan")
    assertNull(SandboxError.parse(ex))
  }

  @Test
  fun `isWorkerLivenessMessage is true for all workers are dead`() {
    assertTrue(SandboxError.isWorkerLivenessMessage("All workers are dead, giving up after 3 retries"))
  }

  @Test
  fun `isWorkerLivenessMessage is true for worker failed to become ready`() {
    assertTrue(SandboxError.isWorkerLivenessMessage("Worker w1 failed to become ready: exited"))
  }

  @Test
  fun `isWorkerLivenessMessage is true for worker exited before becoming ready`() {
    assertTrue(SandboxError.isWorkerLivenessMessage("Worker w1 exited with code 1 before becoming ready"))
  }

  @Test
  fun `isWorkerLivenessMessage is true for worker not started`() {
    assertTrue(SandboxError.isWorkerLivenessMessage("Worker w1 not started"))
  }

  @Test
  fun `isWorkerLivenessMessage is false for Pool not started, lacking the Worker guard`() {
    assertFalse(SandboxError.isWorkerLivenessMessage("Pool not started"))
  }

  @Test
  fun `isWorkerLivenessMessage is false for an unsupported OS message`() {
    assertFalse(SandboxError.isWorkerLivenessMessage("Unsupported OS: MACOS"))
  }

  private class CustomRuntimeException(message: String) : RuntimeException(message)
}
