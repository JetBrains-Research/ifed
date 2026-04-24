package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import java.io.IOException
import java.util.concurrent.TimeoutException

/**
 * Maps a [Throwable] to a closed [ErrorCategory] for server-side aggregation.
 *
 * Phase-agnostic and deterministic: exception messages are inspected only in-memory
 * to disambiguate a few shapes, and the decision is reduced to a single enum value.
 * Any phase-dependent re-mapping (e.g., UNKNOWN→ENGINE_CRASH for FEDERATE) happens
 * at the call site in `AgentRuntime.recordFailure`, not here.
 */
object ErrorClassifier {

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

  fun classify(e: Throwable): ErrorCategory {
    val cause = unwrap(e)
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

    // 7. NETWORK — IOException (covers SocketTimeoutException, ConnectException),
    //    SecurityException (SSRF block), AssignerClientException.
    if (isNetwork(cause)) return ErrorCategory.NETWORK

    // 8. Fallback.
    return ErrorCategory.UNKNOWN
  }

  private fun isTimeout(e: Throwable): Boolean {
    if (e is TimeoutException) return true
    val className = e::class.java.name
    if (className == "kotlinx.coroutines.TimeoutCancellationException") return true
    // gRPC StatusException / StatusRuntimeException carry status code in the message
    // (e.g. "DEADLINE_EXCEEDED: ..."). Treat any of them with DEADLINE_EXCEEDED as timeout.
    val simpleName = e::class.java.simpleName
    if (simpleName == "StatusException" || simpleName == "StatusRuntimeException") {
      val msg = e.message ?: return false
      if (msg.contains("DEADLINE_EXCEEDED")) return true
    }
    return false
  }

  private fun isSandboxFailure(e: Throwable): Boolean {
    // gRPC StatusException / StatusRuntimeException that are NOT deadline-exceeded
    // indicate sandbox RPC failure (worker process boundary).
    val simpleName = e::class.java.simpleName
    if (simpleName == "StatusException" || simpleName == "StatusRuntimeException") return true
    if (e is IllegalStateException) {
      val msg = e.message ?: return false
      return msg.contains("All workers are dead") ||
        msg.contains("Worker") && (msg.contains("not started") || msg.contains("failed to become ready")) ||
        msg.contains("Unsupported OS")
    }
    return false
  }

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
