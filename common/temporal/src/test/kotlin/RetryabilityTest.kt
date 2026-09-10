package org.jetbrains.ifed.common.temporal

import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.ifed.common.std.RetryableFailure
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.Arguments
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

class RetryabilityTest {

  // ---- transient: infrastructure blips -----------------------------------

  @ParameterizedTest(name = "{0}")
  @ValueSource(strings = [
    "All workers are dead, giving up after 3 retries",
    "Worker w1 failed to become ready: exited",
    "Worker w1 exited with code 1 before becoming ready",
    "Worker w1 not started",
  ])
  fun `worker-liveness message is transient`(message: String) {
    assertTrue(Retryability.isTransient(IllegalStateException(message)))
  }

  @Test
  fun `worker execution timeout message is transient`() {
    val ex = RuntimeException("Worker execution timed out after PT10M", TimeoutException())
    assertTrue(Retryability.isTransient(ex))
  }

  @Test
  fun `plain IOException is transient`() {
    assertTrue(Retryability.isTransient(IOException("socket reset")))
  }

  @Test
  fun `plain TimeoutException is transient`() {
    assertTrue(Retryability.isTransient(TimeoutException("deadline")))
  }

  @Test
  fun `real coroutine TimeoutCancellationException is transient despite being a CancellationException`() {
    val ex = assertThrows<TimeoutCancellationException> {
      runBlocking { withTimeout(1) { delay(100) } }
    }
    assertTrue(Retryability.isTransient(ex))
  }

  @Test
  fun `transient failure buried in a cause chain is transient`() {
    val ex = RuntimeException("wrapper", IOException("socket reset"))
    assertTrue(Retryability.isTransient(ex))
  }

  // ---- sandbox-wrapped inner exceptions ------------------------------------

  @ParameterizedTest(name = "{0} -> transient={1}")
  @MethodSource("sandboxCases")
  fun `sandbox-wrapped inner type decides`(innerText: String, expected: Boolean) {
    val ex = RuntimeException("Worker execution failed: $innerText")
    assertEquals(expected, Retryability.isTransient(ex))
  }

  // ---- permanent -----------------------------------------------------------

  // A pool that was never started never will be in this process.
  @Test
  fun `Pool not started is permanent, not a worker-liveness retry`() {
    val ex = IllegalStateException("Pool not started")
    assertFalse(Retryability.isTransient(ex))
  }

  @Test
  fun `unsupported OS is permanent`() {
    val ex = IllegalStateException("Unsupported OS: MACOS")
    assertFalse(Retryability.isTransient(ex))
  }

  @Test
  fun `IllegalArgumentException is permanent`() {
    assertFalse(Retryability.isTransient(IllegalArgumentException("bad config")))
  }

  @Test
  fun `NoSuchElementException is permanent`() {
    assertFalse(Retryability.isTransient(NoSuchElementException("Artifact not found: x")))
  }

  @Test
  fun `plain CancellationException is permanent, unlike a coroutine timeout`() {
    assertFalse(Retryability.isTransient(CancellationException("cancelled")))
  }

  @Test
  fun `unrecognised RuntimeException is permanent by default`() {
    assertFalse(Retryability.isTransient(RuntimeException("boom")))
  }

  // ---- precedence between rules ---------------------------------------------

  @Test
  fun `RetryableFailure marker overrides its own IOException supertype`() {
    val ex = Fake(t = false, cause = null)
    assertFalse(Retryability.isTransient(ex))
  }

  @Test
  fun `cancellation overrides a transient RetryableFailure marker`() {
    val ex = Fake(t = true, cause = CancellationException("cancelled"))
    assertFalse(Retryability.isTransient(ex))
  }

  @Test
  fun `sandbox parse wins over a transient IOException cause`() {
    val ex = RuntimeException("Worker execution failed: ValueError: x", IOException("cause"))
    assertFalse(Retryability.isTransient(ex))
  }

  // MAX_CAUSE_DEPTH caps the walk, so a mutual cause cycle terminates instead of looping forever.
  @Test
  fun `cyclic cause chain terminates instead of hanging`() {
    val a = RuntimeException("a")
    val b = RuntimeException("b")
    a.initCause(b)
    b.initCause(a)
    assertFalse(Retryability.isTransient(a))
  }

  // ---- null messages must not throw ------------------------------------------

  @ParameterizedTest(name = "{0} -> transient={1}")
  @MethodSource("nullMessageCases")
  fun `a null message is classified without throwing`(e: Throwable, expected: Boolean) {
    assertEquals(expected, Retryability.isTransient(e))
  }

  private class Fake(private val t: Boolean, cause: Throwable?) : IOException("x", cause), RetryableFailure {
    override val transient = t
  }

  companion object {
    @JvmStatic
    fun sandboxCases() = listOf(
      Arguments.of("OutOfMemoryError: heap", true),
      Arguments.of("TimeoutException: took too long", true),
      Arguments.of("StatusRuntimeException: UNAVAILABLE", true),
      Arguments.of("IllegalStateException: All workers are dead, giving up after 3 retries", true),
      Arguments.of("ValueError: bad plan at plan.py:12", false),
      Arguments.of("IllegalStateException: Pool not started", false),
    )

    @JvmStatic
    fun nullMessageCases() = listOf(
      Arguments.of(RuntimeException(), false),
      Arguments.of(IllegalStateException(), false),
      Arguments.of(IllegalArgumentException(), false),
      Arguments.of(NoSuchElementException(), false),
      Arguments.of(CancellationException(), false),
      Arguments.of(IOException(), true),
      Arguments.of(TimeoutException(), true),
    )
  }
}
