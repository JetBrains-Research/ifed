package org.jetbrains.ifed.agent.core

import kotlinx.coroutines.CancellationException
import org.jetbrains.ifed.artifactStorage.api.LocalArtifactIOException
import org.jetbrains.ifed.artifactStorage.api.RemoteStorageFailure
import org.jetbrains.ifed.artifactStorage.api.StorageRetriesExhaustedException
import org.jetbrains.ifed.artifactStorage.factory.ChecksumMismatchException
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.engine.api.common.DiagnosedFailure
import org.jetbrains.ifed.engine.api.common.ExecutionStage
import org.jetbrains.ifed.engine.api.common.FailureContext
import org.jetbrains.ifed.engine.api.common.FailureReason
import java.io.FileNotFoundException
import java.net.SocketTimeoutException
import java.net.http.HttpTimeoutException
import java.nio.file.FileSystemException
import java.util.concurrent.TimeoutException

internal class ArtifactTransferFailure(stage: ExecutionStage, cause: Exception) :
  RuntimeException("Artifact transfer failed.", cause), DiagnosedFailure {
  override val stage = stage
  val phase = if (stage == ExecutionStage.RESULT_UPLOAD) ErrorPhase.UPLOAD else ErrorPhase.DOWNLOAD
  private val causes = generateSequence<Throwable>(cause) { it.cause }.take(16).toList()
  override val reason: FailureReason = classify(causes)
  override val context = FailureContext(null, emptyList(), causes.any { it is StorageRetriesExhaustedException })

  private fun classify(causes: List<Throwable>): FailureReason {
    if (causes.any { it is ChecksumMismatchException }) return FailureReason.ARTIFACT_CHECKSUM_MISMATCH
    if (causes.any { it is LocalArtifactIOException || it is FileSystemException || it is FileNotFoundException }) {
      return FailureReason.ARTIFACT_LOCAL_IO_FAILED
    }
    val remote = causes.filterIsInstance<RemoteStorageFailure>()
    val status = remote.firstNotNullOfOrNull { it.statusCode }
    return when {
      status == 401 || status == 403 -> FailureReason.ARTIFACT_ACCESS_DENIED
      status == 404 || causes.any { it is NoSuchElementException } -> FailureReason.ARTIFACT_NOT_FOUND
      status == 408 || status == 504 || causes.any {
        it is SocketTimeoutException || it is HttpTimeoutException || it is TimeoutException
      } -> FailureReason.ARTIFACT_TIMEOUT
      status == 429 -> FailureReason.ARTIFACT_RATE_LIMITED
      status != null && status in 500..599 -> FailureReason.ARTIFACT_STORAGE_UNAVAILABLE
      status == null && remote.isNotEmpty() -> FailureReason.ARTIFACT_CONNECTION_FAILED
      else -> FailureReason.ARTIFACT_TRANSFER_FAILED
    }
  }
}

internal suspend fun <T> artifactTransfer(stage: ExecutionStage, block: suspend () -> T): T = try {
  block()
} catch (error: CancellationException) {
  throw error
} catch (error: Exception) {
  throw ArtifactTransferFailure(stage, error)
}
