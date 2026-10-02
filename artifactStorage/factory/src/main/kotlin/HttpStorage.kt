package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.StorageStatus
import org.jetbrains.ifed.artifactStorage.api.RemoteStorageFailure
import org.jetbrains.ifed.artifactStorage.api.StorageRetriesExhaustedException
import org.jetbrains.ifed.artifactStorage.api.LocalArtifactIOException
import org.jetbrains.ifed.artifactStorage.api.localArtifactIO
import org.jetbrains.ifed.common.std.RetryableFailure
import org.jetbrains.ifed.common.std.isTransientFailure
import java.io.IOException
import java.io.InputStream
import java.io.FilterInputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration

class HttpStorageException(override val statusCode: Int? = null, message: String, cause: Throwable? = null)
  : IOException(message, cause), RetryableFailure, RemoteStorageFailure {
  // no status means the request got no HTTP answer at all
  override val transient get() = statusCode == null || statusCode in StorageStatus.RETRIABLE
}

class HttpStorage(private val spec: ArtifactStorageSpec.Http) : ArtifactStorage {
  companion object {
    init {
      System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host")
    }
    // connectTimeout bounds connection setup; per-request .timeout bounds time-to-response. Without
    // them a stuck connection blocks send() forever and never reaches withRetry (observed as agents
    // hung on a state download). On timeout the JDK throws HttpTimeoutException (an IOException) -> retried.
    private val CONNECT_TIMEOUT = Duration.ofSeconds(30)
    private val READ_REQUEST_TIMEOUT = Duration.ofSeconds(60)
    private val WRITE_REQUEST_TIMEOUT = Duration.ofMinutes(2)
    private val httpClient = HttpClient.newBuilder()
      .followRedirects(HttpClient.Redirect.NORMAL)
      .connectTimeout(CONNECT_TIMEOUT)
      .build()

    private const val MAX_ATTEMPTS = 5
    private const val BASE_BACKOFF_MS = 500L
    private const val MAX_BACKOFF_MS = 8_000L

    private val FORBIDDEN_PATH_PATTERNS = listOf("..", "//", ":", "@", "#", "\u0000")

    private fun validateAndResolvePath(baseEndpoint: String, path: String): URI {
      if (path.startsWith("//")) {
        throw IllegalArgumentException("Invalid path: protocol-relative URL not allowed")
      }
      val normalizedPath = path.removePrefix("/")
      for (pattern in FORBIDDEN_PATH_PATTERNS) {
        if (normalizedPath.contains(pattern)) {
          throw IllegalArgumentException("Invalid path: contains forbidden pattern '$pattern'")
        }
      }
      val baseUri = URI.create(baseEndpoint.trimEnd('/') + "/")
      val resolvedUri = baseUri.resolve(normalizedPath)
      if (resolvedUri.host != baseUri.host || resolvedUri.scheme != baseUri.scheme) {
        throw IllegalArgumentException("Invalid path: would redirect to different host")
      }
      return resolvedUri
    }

    // Strip the signed-URL query so failure messages can't leak signature tokens.
    private fun safeUri(uri: URI): String = uri.toString().substringBefore('?')
  }

  // Bounded retry with exponential backoff + jitter for transient HTTP/IO failures.
  private suspend fun <T> withRetry(block: suspend () -> T): T {
    var attempt = 0
    while (true) {
      attempt++
      try {
        return block()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        if (!isTransientFailure(e)) throw e
        if (attempt >= MAX_ATTEMPTS) {
          val failure = if (e is IOException && e !is RemoteStorageFailure)
            HttpStorageException(message = "Artifact request failed.", cause = e) else e
          throw StorageRetriesExhaustedException(failure)
        }
        val backoff = (BASE_BACKOFF_MS shl (attempt - 1)).coerceAtMost(MAX_BACKOFF_MS)
        delay(backoff + (0..250).random())
      }
    }
  }

  override suspend fun read(ref: ArtifactReference): InputStream = try {
    val uri = validateAndResolvePath(spec.endpoint, ref.path)
    withRetry {
      withContext(Dispatchers.IO) {
        val requestBuilder = HttpRequest.newBuilder()
          .uri(uri)
          .timeout(READ_REQUEST_TIMEOUT)
          .GET()
        spec.hostHeader?.let { requestBuilder.header("Host", it) }
        val response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() !in 200..299) {
          response.body().use {
            throw HttpStorageException(response.statusCode(), "Download from ${safeUri(uri)} failed with code ${response.statusCode()}")
          }
        }
        HttpArtifactInputStream(response.body())
      }
    }
  } catch (e: CancellationException) {
    throw e
  } catch (e: IllegalArgumentException) {
    throw e
  } catch (e: HttpStorageException) {
    throw e
  } catch (e: StorageRetriesExhaustedException) {
    throw e
  } catch (e: Exception) {
    throw HttpStorageException(message = "Failed to read artifact from HTTP storage: ${ref.path}", cause = e)
  }

  override suspend fun write(path: String, content: InputStream) = try {
    val uri = validateAndResolvePath(spec.endpoint, path)
    // Spool body to a temp file once so it can be replayed across retries with O(1) heap.
    withContext(Dispatchers.IO) {
      val tmp = localArtifactIO { Files.createTempFile("ifed-upload", ".tmp") }
      AutoCloseable { localArtifactIO { Files.deleteIfExists(tmp) }; Unit }.use {
        localArtifactIO {
          content.use { input -> Files.newOutputStream(tmp).use { input.copyTo(it) } }
        }
        withRetry {
          val requestBuilder = HttpRequest.newBuilder()
            .uri(uri)
            .timeout(WRITE_REQUEST_TIMEOUT)
            .PUT(HttpRequest.BodyPublishers.ofFile(tmp))
            .header("Content-Type", "application/octet-stream")
          spec.hostHeader?.let { requestBuilder.header("Host", it) }
          val response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString())
          if (response.statusCode() !in 200..299) {
            throw HttpStorageException(response.statusCode(), "Upload to ${safeUri(uri)} failed with code ${response.statusCode()}: ${response.body()}")
          }
        }
      }
    }
    ArtifactReference(path, "")
  } catch (e: CancellationException) {
    throw e
  } catch (e: IllegalArgumentException) {
    throw e
  } catch (e: HttpStorageException) {
    throw e
  } catch (e: StorageRetriesExhaustedException) {
    throw e
  } catch (e: LocalArtifactIOException) {
    throw e
  } catch (e: Exception) {
    throw HttpStorageException(message = "Failed to write artifact to HTTP storage ($spec): $path", cause = e)
  }

  override val accessStorage = spec

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref

  override suspend fun writeAccess(path: String, duration: Duration): String {
    validateAndResolvePath(spec.endpoint, path) // reject here, not only when the upload runs
    return path
  }
}

private class HttpArtifactInputStream(source: InputStream) : FilterInputStream(source) {
  private inline fun <T> readRemote(block: () -> T): T = try {
    block()
  } catch (error: IOException) {
    throw HttpStorageException(message = "Artifact response stream failed.", cause = error)
  }

  override fun read(): Int = readRemote { `in`.read() }
  override fun read(buffer: ByteArray, offset: Int, length: Int): Int = readRemote { `in`.read(buffer, offset, length) }
  override fun close() = readRemote { `in`.close() }
}
