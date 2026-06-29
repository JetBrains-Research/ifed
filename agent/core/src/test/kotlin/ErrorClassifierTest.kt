package org.jetbrains.ifed.agent.core

import org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException
import org.jetbrains.ifed.artifactStorage.factory.HttpStorageException
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.IOException

class ErrorClassifierTest {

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
