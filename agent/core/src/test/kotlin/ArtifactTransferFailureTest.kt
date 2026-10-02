package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.LocalArtifactIOException
import org.jetbrains.ifed.artifactStorage.api.RemoteStorageFailure
import org.jetbrains.ifed.artifactStorage.api.StorageRetriesExhaustedException
import org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException
import org.jetbrains.ifed.artifactStorage.factory.HttpStorageException
import org.jetbrains.ifed.assigner.api.http.ErrorCategory
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.api.http.FailureCount
import org.jetbrains.ifed.common.serialize.jsonMapper
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.engine.api.common.FailureReason
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import java.io.IOException
import java.net.http.HttpTimeoutException
import java.net.SocketTimeoutException
import java.nio.file.AccessDeniedException
import kotlin.test.*

class ArtifactTransferFailureTest {
  @ParameterizedTest
  @CsvSource("401, ARTIFACT_ACCESS_DENIED, ARTIFACT_STORAGE", "403, ARTIFACT_ACCESS_DENIED, ARTIFACT_STORAGE",
    "404, ARTIFACT_NOT_FOUND, ARTIFACT_STORAGE", "408, ARTIFACT_TIMEOUT, TIMEOUT", "504, ARTIFACT_TIMEOUT, TIMEOUT",
    "429, ARTIFACT_RATE_LIMITED, NETWORK", "500, ARTIFACT_STORAGE_UNAVAILABLE, NETWORK",
    "503, ARTIFACT_STORAGE_UNAVAILABLE, NETWORK", "400, ARTIFACT_TRANSFER_FAILED, ARTIFACT_STORAGE")
  fun `HTTP status maps to a closed reason and category`(status: Int, reason: FailureReason, category: ErrorCategory) {
    val failure = ArtifactTransferFailure(ExecutionStage.INPUT_STATE_DOWNLOAD,
      HttpStorageException(status, "PRIVATE_URL?token=PRIVATE_TOKEN PRIVATE_BODY"))
    assertEquals(reason, failure.reason)
    assertEquals(category, ErrorClassifier.classify(failure))
    assertEquals(false, failure.context.retriesExhausted)
    assertEquals(ErrorPhase.DOWNLOAD, failure.phase)
    val report = FailureCount.report(failure.reason, failure.stage, failure.context)
    assertFalse(jsonMapper().writeValueAsString(report).contains("PRIVATE_"))
  }

  @Test
  fun `wrapped retry failures retain the final cause without inferring exhaustion`() {
    val timeout = HttpStorageException(message = "private", cause = HttpTimeoutException("private"))
    val plain = ArtifactTransferFailure(ExecutionStage.RESULT_UPLOAD, timeout)
    val retried = ArtifactTransferFailure(ExecutionStage.RESULT_UPLOAD,
      StorageRetriesExhaustedException(StorageRetriesExhaustedException(timeout)))
    assertEquals(FailureReason.ARTIFACT_TIMEOUT, plain.reason)
    assertEquals(plain.reason, retried.reason)
    assertEquals(false, plain.context.retriesExhausted)
    assertEquals(true, retried.context.retriesExhausted)
    assertEquals(ErrorPhase.UPLOAD, retried.phase)
  }

  @Test
  fun `download body timeout uses the existing timeout diagnostic`() {
    val failure = ArtifactTransferFailure(ExecutionStage.INPUT_STATE_DOWNLOAD,
      StorageRetriesExhaustedException(HttpStorageException(message = "private", cause = SocketTimeoutException("private"))))
    assertEquals(FailureReason.ARTIFACT_TIMEOUT, failure.reason)
    assertEquals(ErrorCategory.TIMEOUT, ErrorClassifier.classify(failure))
    assertEquals(ErrorPhase.DOWNLOAD, failure.phase)
    assertEquals(true, failure.context.retriesExhausted)
  }

  @Test
  fun `file errors are distinguished from connection failures and unknown exceptions`() {
    val cases = listOf(
      HttpStorageException(message = "private") to FailureReason.ARTIFACT_CONNECTION_FAILED,
      HttpStorageException(message = "private", cause = AccessDeniedException("/private/file")) to FailureReason.ARTIFACT_LOCAL_IO_FAILED,
      LocalArtifactIOException(IOException("private disk error")) to FailureReason.ARTIFACT_LOCAL_IO_FAILED,
      ChecksumMismatchException("private", "private", "private") to FailureReason.ARTIFACT_CHECKSUM_MISMATCH,
      NoSuchElementException("private") to FailureReason.ARTIFACT_NOT_FOUND,
      IOException("HTTP 403 PRIVATE_SENTINEL") to FailureReason.ARTIFACT_TRANSFER_FAILED,
    )
    for ((cause, reason) in cases) {
      val failure = ArtifactTransferFailure(ExecutionStage.PLAN_DOWNLOAD, cause)
      assertEquals(reason, failure.reason)
      assertFalse(jsonMapper().writeValueAsString(FailureCount.report(reason, failure.stage, failure.context)).contains("private"))
    }
  }

  @Test
  fun `non HTTP storage providers use the same typed status contract`() {
    val cause = object : IOException("private"), RemoteStorageFailure { override val statusCode = 403 }
    assertEquals(FailureReason.ARTIFACT_ACCESS_DENIED, ArtifactTransferFailure(ExecutionStage.RESULT_UPLOAD, cause).reason)
  }

  @Test
  fun `cancellation is never converted into a reported transfer failure`() = runTest {
    val cancelled = CancellationException("cancelled")
    assertSame(cancelled, assertFailsWith<CancellationException> {
      artifactTransfer(ExecutionStage.PLAN_DOWNLOAD) { throw cancelled }
    })
  }
}
