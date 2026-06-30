package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.time.Duration

interface ArtifactStorage : AutoCloseable {
  val accessStorage: ArtifactStorageSpec
  suspend fun read(ref: ArtifactReference): InputStream
  suspend fun write(path: String, content: InputStream): ArtifactReference
  suspend fun readAccess(ref: ArtifactReference, duration: Duration): ArtifactReference
  suspend fun writeAccess(path: String, duration: Duration): String

  suspend fun download(source: ArtifactReference, target: Path): Path {
    val targetFile = target.toFile()
    var attempt = 0
    while (true) {
      try {
        if (targetFile.exists()) targetFile.delete()
        withContext(Dispatchers.IO) {
          targetFile.parentFile.mkdirs()
          targetFile.createNewFile()
          read(source).use { input ->
            targetFile.outputStream().buffered(BUFFER_SIZE).use { output ->
              input.copyTo(output, BUFFER_SIZE)
            }
          }
        }
        return targetFile.toPath()
      } catch (e: Exception) {
        // Transient store errors (truncated stream, checksum mismatch, network) are retried with
        // backoff, re-fetching the whole object so the checksum re-verifies each attempt.
        attempt++
        if (attempt >= DOWNLOAD_MAX_ATTEMPTS || !isTransientDownloadError(e)) {
          targetFile.delete()
          throw e
        }
        delay(DOWNLOAD_RETRY_BASE_MS shl (attempt - 1))
      }
    }
  }

  private fun isTransientDownloadError(e: Throwable): Boolean =
    generateSequence(e) { it.cause }.take(8).any {
      it is IOException ||
        it::class.java.simpleName == "ChecksumMismatchException" ||
        it::class.java.simpleName == "HttpStorageException"
    }

  suspend fun upload(source: Path, target: String): ArtifactReference {
    val srcFile = source.toFile()
    return withContext(Dispatchers.IO) {
      require(srcFile.exists()) { "Cannot upload: source file does not exist: $source" }
      srcFile.inputStream().buffered(BUFFER_SIZE).use { write(target, it) }
    }
  }

  companion object {
    const val BUFFER_SIZE = 65536
    private const val DOWNLOAD_MAX_ATTEMPTS = 3
    private const val DOWNLOAD_RETRY_BASE_MS = 500L
  }

  override fun close() {}
}
