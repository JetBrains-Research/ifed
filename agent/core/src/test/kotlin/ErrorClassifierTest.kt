package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException
import org.jetbrains.ifed.artifactStorage.factory.HttpStorageException
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.engine.sandbox.api.WorkerMemoryLimitException
import org.jetbrains.ifed.engine.api.common.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.IOException

class ErrorClassifierTest {
  @Test
  fun `source bounds failures are configuration errors even with misleading causes`() {
    for (reason in listOf(FailureReason.SOURCE_EMPTY, FailureReason.SOURCE_RANK_INVALID,
      FailureReason.INSUFFICIENT_ROWS_FOR_HOLDOUT)) {
      val failure = ExecutionFailure(reason, ExecutionStage.SOURCE_PREPARATION, IOException("network"))
      assertEquals(ErrorCategory.INVALID_CONFIG, ErrorClassifier.classify(failure))
    }
  }


  @Test
  fun `confirmed worker OOM is classified independently of budget rejection`() {
    assertEquals(ErrorCategory.OUT_OF_MEMORY, ErrorClassifier.classify(WorkerMemoryLimitException()))
    for (status in listOf(io.grpc.Status.UNAVAILABLE, io.grpc.Status.DEADLINE_EXCEEDED)) {
      val failure = ExecutionFailure(FailureReason.WORKER_OOM_KILLED, ExecutionStage.SOURCE_PREPARATION, status.asException())
      assertEquals(ErrorCategory.OUT_OF_MEMORY, ErrorClassifier.classify(failure))
    }
    for (type in listOf("MaterializationLimitException", "DatasetSizeLimitException")) {
      assertEquals(ErrorCategory.INVALID_CONFIG, ErrorClassifier.classify(RuntimeException("Worker execution failed: $type: fixed description")))
    }
  }

  // ---- HttpStorageException → NETWORK -----------------------------------

  @Test
  fun `bare HttpStorageException classifies as NETWORK`() {
    val ex = HttpStorageException(500, "upstream error")
    assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(ex))
  }

  @Test
  fun `HttpStorageException with 503 status classifies as NETWORK`() {
    val ex = HttpStorageException(503, "service unavailable")
    assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(ex))
  }

  @Test
  fun `HttpStorageException with null statusCode classifies as NETWORK`() {
    // Null statusCode arises when the connection is refused before a response arrives.
    val ex = HttpStorageException(null, "connection reset")
    assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(ex))
  }

  // Proves cause-chain walk: the outer RuntimeException itself carries no classification signal.
  @Test
  fun `HttpStorageException wrapped in RuntimeException classifies as NETWORK`() {
    val storage = HttpStorageException(503, "storage down")
    val wrapper = RuntimeException("upload failed", storage)
    assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(wrapper))
  }

  // Proves multi-level nesting still reaches HttpStorageException via the chain walk.
  @Test
  fun `HttpStorageException wrapped two levels deep classifies as NETWORK`() {
    val storage = HttpStorageException(502, "bad gateway")
    val mid = RuntimeException("io wrap", storage)
    val outer = RuntimeException("task wrap", mid)
    assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(outer))
  }

  // ---- Worker / sandbox timeouts → TIMEOUT -------------------------------

  // WorkerPool wraps a sandbox gRPC DEADLINE_EXCEEDED as this bare RuntimeException.
  @Test
  fun `worker execution timeout classifies as TIMEOUT`() {
    val ex = RuntimeException("Worker execution timed out after PT10M")
    assertEquals(ErrorCategory.TIMEOUT, ErrorClassifier.classify(ex))
  }

  // The deadline signal may sit on the wrapper's cause — the chain walk must reach it.
  @Test
  fun `worker timeout with grpc deadline cause classifies as TIMEOUT`() {
    val grpc = RuntimeException("DEADLINE_EXCEEDED: deadline exceeded after 599s")
    val wrapper = RuntimeException("Worker execution timed out after PT10M", grpc)
    assertEquals(ErrorCategory.TIMEOUT, ErrorClassifier.classify(wrapper))
  }

  @Test
  fun `TimeoutException nested in cause chain classifies as TIMEOUT`() {
    val timeout = java.util.concurrent.TimeoutException("deadline")
    val outer = RuntimeException("task wrap", RuntimeException("io wrap", timeout))
    assertEquals(ErrorCategory.TIMEOUT, ErrorClassifier.classify(outer))
  }

  @Test
  fun `bare TimeoutException classifies as TIMEOUT`() {
    assertEquals(ErrorCategory.TIMEOUT, ErrorClassifier.classify(java.util.concurrent.TimeoutException("x")))
  }

  // Direct gRPC deadline (matched by simple name, like io.grpc.StatusException) — TIMEOUT wins over SANDBOX_FAILURE.
  @Test
  fun `StatusException with DEADLINE_EXCEEDED classifies as TIMEOUT`() {
    assertEquals(ErrorCategory.TIMEOUT, ErrorClassifier.classify(StatusException("DEADLINE_EXCEEDED: deadline exceeded")))
  }

  // Regression guard for the chain walk: non-deadline gRPC failures must stay SANDBOX_FAILURE.
  @Test
  fun `StatusException without DEADLINE_EXCEEDED classifies as SANDBOX_FAILURE`() {
    assertEquals(ErrorCategory.SANDBOX_FAILURE, ErrorClassifier.classify(StatusException("UNAVAILABLE: connection refused")))
  }

  // ---- Worker startup failures → SANDBOX_FAILURE -------------------------

  @Test
  fun `worker failed to become ready classifies as SANDBOX_FAILURE`() {
    val ex = IllegalStateException("Worker abc failed to become ready: no startup progress for 31s")
    assertEquals(ErrorCategory.SANDBOX_FAILURE, ErrorClassifier.classify(ex))
  }

  @Test
  fun `worker exited before becoming ready classifies as SANDBOX_FAILURE`() {
    val ex = IllegalStateException("Worker abc exited with code 137 before becoming ready")
    assertEquals(ErrorCategory.SANDBOX_FAILURE, ErrorClassifier.classify(ex))
  }

  @Test
  fun `all workers dead classifies as SANDBOX_FAILURE`() {
    val ex = IllegalStateException("All workers are dead, giving up after 5 retries")
    assertEquals(ErrorCategory.SANDBOX_FAILURE, ErrorClassifier.classify(ex))
  }

  // ---- Regression: existing classification rules stay unchanged ----------

  @Test
  fun `IllegalArgumentException classifies as INVALID_CONFIG`() {
    assertEquals(ErrorCategory.INVALID_CONFIG, ErrorClassifier.classify(IllegalArgumentException("bad arg")))
  }

  @Test
  fun `plain IOException classifies as NETWORK`() {
    // HttpStorageException is an IOException; plain IOException must still map NETWORK independently.
    assertEquals(ErrorCategory.NETWORK, ErrorClassifier.classify(IOException("socket reset")))
  }

  @Test
  fun `OutOfMemoryError classifies as OUT_OF_MEMORY`() {
    assertEquals(ErrorCategory.OUT_OF_MEMORY, ErrorClassifier.classify(OutOfMemoryError("gc overhead")))
  }

  @Test
  fun `unclassified RuntimeException classifies as UNKNOWN`() {
    assertEquals(ErrorCategory.UNKNOWN, ErrorClassifier.classify(RuntimeException("random crash")))
  }

  @Test
  fun `ChecksumMismatchException classifies as CHECKSUM_FAILED`() {
    val ex = ChecksumMismatchException("/artifacts/state.bin", "abc123", "deadbeef")
    assertEquals(ErrorCategory.CHECKSUM_FAILED, ErrorClassifier.classify(ex))
  }
}

// Mirrors io.grpc.StatusException by simple name, which is how ErrorClassifier matches it.
private class StatusException(message: String) : Exception(message)
