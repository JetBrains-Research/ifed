package org.jetbrains.ifed.common.temporal

import kotlinx.coroutines.TimeoutCancellationException
import org.jetbrains.ifed.common.std.RetryableFailure
import org.jetbrains.ifed.common.std.SandboxError
import java.io.IOException
import java.util.concurrent.CancellationException
import java.util.concurrent.TimeoutException

/** Answers "would repeating the same call help", for activity retry decisions. */
object Retryability {

  private const val MAX_CAUSE_DEPTH = 16 // cycle-safety cap; real wrapper chains are 2-4 deep

  fun isTransient(e: Throwable): Boolean {
    val chain = generateSequence(e) { it.cause }.take(MAX_CAUSE_DEPTH).toList()

    // 1. Sandbox-wrapped: the real type crossed the process boundary as text, decide on its name.
    chain.firstNotNullOfOrNull { SandboxError.parse(it) }?.let { return isTransientSandboxInner(it) }

    // 2. Cancellation is a verdict from elsewhere, not a blip — except a coroutine timeout.
    if (chain.any { it is CancellationException && it !is TimeoutCancellationException }) return false

    // 3. The failure classifies itself.
    chain.filterIsInstance<RetryableFailure>().firstOrNull()?.let { return it.transient }

    // 4. Verdicts a retry cannot change.
    if (chain.any { it is NoSuchElementException || it is IllegalArgumentException }) return false

    // 5. Infrastructure blips.
    if (chain.any { isTransientFrame(it) }) return true

    // 6. Unrecognised failures fail fast rather than spin.
    return false
  }

  private fun isTransientSandboxInner(inner: SandboxError.Inner): Boolean = when (inner.typeName) {
    "OutOfMemoryError", "TimeoutException", "TimeoutCancellationException",
    "StatusException", "StatusRuntimeException" -> true
    "IllegalStateException" -> SandboxError.isWorkerLivenessMessage(inner.message)
    // A plan bug (ValueError, IllegalArgumentException, ...) reproduces on every attempt.
    else -> false
  }

  private fun isTransientFrame(e: Throwable): Boolean {
    if (e is IOException) return true
    if (e is TimeoutException) return true
    if (e is TimeoutCancellationException) return true
    val simpleName = e::class.java.simpleName
    if (simpleName == "StatusException" || simpleName == "StatusRuntimeException") return true
    val msg = e.message ?: return false
    if (msg.startsWith("Worker execution timed out")) return true
    return e is IllegalStateException && SandboxError.isWorkerLivenessMessage(msg)
  }
}
