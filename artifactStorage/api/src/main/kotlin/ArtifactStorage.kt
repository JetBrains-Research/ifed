package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.common.std.RetryableFailure
import org.jetbrains.ifed.common.std.isTransientFailure
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.file.Path
import java.time.Duration

class MaxDownloadSizeExceededException(message: String) : Exception(message), RetryableFailure {
  override val transient = false
}

interface ArtifactStorage : AutoCloseable {
  val accessStorage: ArtifactStorageSpec
  suspend fun read(ref: ArtifactReference): InputStream
  suspend fun write(path: String, content: InputStream): ArtifactReference
  suspend fun readAccess(ref: ArtifactReference, duration: Duration): ArtifactReference
  suspend fun writeAccess(path: String, duration: Duration): String

  suspend fun download(source: ArtifactReference, target: Path, maxBytes: Long? = null): Path {
    val targetFile = target.toFile()
    var attempt = 0
    while (true) {
      try {
        if (targetFile.exists()) targetFile.delete()
        withContext(Dispatchers.IO) {
          localArtifactIO {
            targetFile.parentFile.mkdirs()
            targetFile.createNewFile()
          }
          read(source).use { raw ->
            val input = if (maxBytes != null) SizeLimitedInputStream(raw, maxBytes) else raw
            LocalArtifactOutputStream(localArtifactIO { targetFile.outputStream() }).buffered(BUFFER_SIZE).use { output ->
              input.copyTo(output, BUFFER_SIZE)
            }
          }
        }
        return targetFile.toPath()
      } catch (e: CancellationException) {
        targetFile.delete()
        throw e
      } catch (e: Exception) {
        // Each attempt re-fetches from byte 0; the failure's own verdict decides if there is another.
        attempt++
        val transient = isTransientFailure(e)
        if (attempt >= DOWNLOAD_MAX_ATTEMPTS || !transient) {
          targetFile.delete()
          if (transient) throw StorageRetriesExhaustedException(e)
          throw e
        }
        delay(DOWNLOAD_RETRY_BASE_MS shl (attempt - 1))
      }
    }
  }

  suspend fun upload(source: Path, target: String): ArtifactReference {
    val srcFile = source.toFile()
    return withContext(Dispatchers.IO) {
      LocalArtifactInputStream(localArtifactIO { srcFile.inputStream() }).buffered(BUFFER_SIZE).use { write(target, it) }
    }
  }

  private class SizeLimitedInputStream(
    private val delegate: InputStream,
    private val maxBytes: Long,
  ) : FilterInputStream(delegate) {
    private var bytesRead: Long = 0

    override fun read(): Int {
      val b = delegate.read()
      if (b >= 0) {
        bytesRead++
        checkLimit()
      }
      return b
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      // cap the read one byte past the limit so an oversized artifact can't over-read a whole buffer
      val allowed = minOf(len.toLong(), maxBytes - bytesRead + 1).toInt()
      val n = delegate.read(b, off, allowed)
      if (n > 0) {
        bytesRead += n
        checkLimit()
      }
      return n
    }

    override fun skip(n: Long): Long {
      val buf = ByteArray(minOf(n, 8192).toInt())
      var skipped = 0L
      while (skipped < n) {
        val toRead = minOf(n - skipped, buf.size.toLong()).toInt()
        val r = read(buf, 0, toRead)
        if (r < 0) break
        skipped += r
      }
      return skipped
    }

    private fun checkLimit() {
      if (bytesRead > maxBytes) {
        throw MaxDownloadSizeExceededException("Download exceeded maximum size of $maxBytes bytes")
      }
    }
  }

  companion object {
    const val BUFFER_SIZE = 65536
    private const val DOWNLOAD_MAX_ATTEMPTS = 3
    private const val DOWNLOAD_RETRY_BASE_MS = 500L
  }

  override fun close() {}
}
