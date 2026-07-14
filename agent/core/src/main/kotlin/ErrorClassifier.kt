package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import java.io.IOException
import java.util.concurrent.TimeoutException

/**
 * Maps a [Throwable] to a closed [ErrorCategory] for server-side aggregation.
 *
 * Phase-agnostic and deterministic: exception messages are inspected only in-memory
 * to disambiguate a few shapes, and the decision is reduced to a single enum value.
 * If no rule fires, the result is [ErrorCategory.UNKNOWN] — callers must not
 * second-guess that verdict based on phase.
 */
object ErrorClassifier {

  private const val WORKER_EXEC_PREFIX = "Worker execution failed: "
  private const val MAX_CAUSE_DEPTH = 16 // cycle-safety cap; real wrapper chains are 2-4 deep

  /**
   * Unwraps known marker wrappers (e.g. `AgentRuntime.UploadFailedException`) by
   * following [Throwable.cause] when the outer frame carries no classification
   * signal of its own. Only unwraps one level to stay deterministic.
   */
  private fun unwrap(e: Throwable): Throwable {
    // AgentRuntime wraps upload IO failures in a private UploadFailedException that
    // re-uses the underlying cause's message — classify the cause instead so the
    // category reflects the real failure (NETWORK etc.) rather than "RuntimeException".
    val name = e::class.java.simpleName
    if (name == "UploadFailedException" && e.cause != null) return e.cause!!
    return e
  }

  /**
   * The sandbox WorkerPool wraps sandbox-side errors as
   * `RuntimeException("Worker execution failed: <SimpleName>: <message> at <file>:<line>")`
   * because the original Throwable can't cross the worker process boundary.
   * Recover the inner SimpleName + message so classification rules can match.
   */
  private data class SandboxInner(val typeName: String, val message: String)

  private fun unwrapSandbox(e: Throwable): SandboxInner? {
    if (e::class.java != RuntimeException::class.java) return null
    val msg = e.message ?: return null
    if (!msg.startsWith(WORKER_EXEC_PREFIX)) return null
    val rest = msg.removePrefix(WORKER_EXEC_PREFIX)
    val sep = rest.indexOf(": ")
    if (sep <= 0) return null
    val typeName = rest.substring(0, sep)
    // Strip " at <file>:<line>" location suffix added by ErrorExtractor.
    val cleaned = rest.substring(sep + 2).replace(Regex(" at [^\\s]+:\\d+$"), "")
    return SandboxInner(typeName, cleaned)
  }

  fun classify(e: Throwable): ErrorCategory {
    val cause = unwrap(e)

    // 0. Sandbox-wrapped errors: parse the inner type+message before applying rules.
    unwrapSandbox(cause)?.let { return classifyByName(it.typeName, it.message) }

    // 1. OOM — unambiguous.
    if (cause is OutOfMemoryError) return ErrorCategory.OUT_OF_MEMORY

    // 2. Explicit timeouts. gRPC DEADLINE_EXCEEDED is identified by substring match
    //    against the message since StatusException/StatusRuntimeException carry the
    //    code textually as part of their canonical message format.
    if (isTimeout(cause)) return ErrorCategory.TIMEOUT

    // 3. Checksum mismatch — identified by class simple name so we don't need a
    //    direct dependency on artifactStorage:factory from this module.
    if (cause::class.java.simpleName == "ChecksumMismatchException") return ErrorCategory.CHECKSUM_FAILED

    // 4. Sandbox / worker-pool runtime-state failures.
    if (isSandboxFailure(cause)) return ErrorCategory.SANDBOX_FAILURE

    // 5. DATASET_UNAVAILABLE — KotlinAgentEngine throws error("No versions for ...").
    if (isDatasetUnavailable(cause)) return ErrorCategory.DATASET_UNAVAILABLE

    // 6. INVALID_CONFIG — broad; IllegalArgumentException covers require()/require() guards.
    if (cause is IllegalArgumentException) return ErrorCategory.INVALID_CONFIG

    // Storage HTTP failures (transient remote IO) — match anywhere in the cause chain.
    if (generateSequence(e) { it.cause }.any { it::class.java.simpleName == "HttpStorageException" }) return ErrorCategory.NETWORK

    // 7. NETWORK — IOException (covers SocketTimeoutException, ConnectException),
    //    SecurityException (SSRF block), AssignerClientException.
    if (isNetwork(cause)) return ErrorCategory.NETWORK

    // 8. Fallback.
    return ErrorCategory.UNKNOWN
  }

  /**
   * Classifies based on a SimpleName + message — used for errors that crossed the
   * sandbox boundary as strings. Matches the same taxonomy as [classify].
   */
  private fun classifyByName(typeName: String, message: String): ErrorCategory {
    if (typeName == "OutOfMemoryError") return ErrorCategory.OUT_OF_MEMORY
    if (typeName == "TimeoutException" || typeName == "TimeoutCancellationException") return ErrorCategory.TIMEOUT
    if ((typeName == "StatusException" || typeName == "StatusRuntimeException")) {
      return if (message.contains("DEADLINE_EXCEEDED")) ErrorCategory.TIMEOUT
      else ErrorCategory.SANDBOX_FAILURE
    }
    if (typeName == "ChecksumMismatchException") return ErrorCategory.CHECKSUM_FAILED
    if (typeName == "IllegalStateException") {
      if (message.startsWith("No versions for")) return ErrorCategory.DATASET_UNAVAILABLE
      if (isWorkerStartupFailureMessage(message)) return ErrorCategory.SANDBOX_FAILURE
      // require()/check() inside engine code typically guard configuration invariants.
      return ErrorCategory.INVALID_CONFIG
    }
    if (typeName == "InvalidPytorchConfig") return ErrorCategory.INVALID_CONFIG
    if (typeName == "IllegalArgumentException") return ErrorCategory.INVALID_CONFIG
    if (typeName == "IOException" || typeName == "SecurityException" || typeName == "AssignerClientException") {
      return ErrorCategory.NETWORK
    }
    // Engine/sandbox produced an error of an unknown kind — at least it's not a generic UNKNOWN.
    return ErrorCategory.ENGINE_CRASH
  }

  // WorkerPool buries the gRPC DEADLINE_EXCEEDED one level down as the cause, so walk the chain.
  private fun isTimeout(e: Throwable): Boolean =
    generateSequence(e) { it.cause }.take(MAX_CAUSE_DEPTH).any { isTimeoutFrame(it) }

  private fun isTimeoutFrame(e: Throwable): Boolean {
    if (e is TimeoutException) return true
    if (e::class.java.name == "kotlinx.coroutines.TimeoutCancellationException") return true
    val msg = e.message
    if (msg != null && msg.startsWith("Worker execution timed out")) return true
    // gRPC StatusException / StatusRuntimeException carry status code in the message
    // (e.g. "DEADLINE_EXCEEDED: ..."). Treat any of them with DEADLINE_EXCEEDED as timeout.
    val simpleName = e::class.java.simpleName
    if (simpleName == "StatusException" || simpleName == "StatusRuntimeException") {
      if (msg != null && msg.contains("DEADLINE_EXCEEDED")) return true
    }
    return false
  }

  private fun isSandboxFailure(e: Throwable): Boolean {
    // gRPC StatusException / StatusRuntimeException that are NOT deadline-exceeded
    // indicate sandbox RPC failure (worker process boundary).
    val simpleName = e::class.java.simpleName
    if (simpleName == "StatusException" || simpleName == "StatusRuntimeException") return true
    if (e is IllegalStateException) {
      return isWorkerStartupFailureMessage(e.message ?: return false)
    }
    return false
  }

  // Worker-pool startup/liveness failures (ProcessWorkerRuntime / WorkerPool) → SANDBOX_FAILURE.
  private fun isWorkerStartupFailureMessage(msg: String): Boolean =
    msg.contains("All workers are dead") ||
      msg.contains("Unsupported OS") ||
      (msg.contains("Worker") &&
        (msg.contains("not started") || msg.contains("failed to become ready") || msg.contains("before becoming ready")))

  private fun isDatasetUnavailable(e: Throwable): Boolean {
    if (e !is IllegalStateException) return false
    val msg = e.message ?: return false
    return msg.startsWith("No versions for")
  }

  private fun isNetwork(e: Throwable): Boolean {
    if (e is IOException) return true
    if (e is SecurityException) return true
    val simpleName = e::class.java.simpleName
    if (simpleName == "AssignerClientException") return true
    return false
  }
}
