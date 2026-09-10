package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.api.StorageStatus
import org.jetbrains.ifed.common.std.RetryableFailure
import org.jetbrains.ifed.common.std.isTransientFailure
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.time.Duration

class HttpStorageException(val statusCode: Int? = null, message: String, cause: Throwable? = null)
  : IOException(message, cause), RetryableFailure {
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
      } catch (e: Exception) {
        if (attempt >= MAX_ATTEMPTS || !isTransientFailure(e)) throw e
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
          throw HttpStorageException(response.statusCode(), "Download from ${safeUri(uri)} failed with code ${response.statusCode()}")
        }
        response.body()
      }
    }
  } catch (e: IllegalArgumentException) {
    throw e
  } catch (e: HttpStorageException) {
    throw e
  } catch (e: Exception) {
    throw HttpStorageException(message = "Failed to read artifact from HTTP storage: ${ref.path}", cause = e)
  }

  override suspend fun write(path: String, content: InputStream) = try {
    val uri = validateAndResolvePath(spec.endpoint, path)
    // Spool body to a temp file once so it can be replayed across retries with O(1) heap.
    val tmp = withContext(Dispatchers.IO) {
      val t = Files.createTempFile("ifed-upload", ".tmp")
      content.use { input -> Files.newOutputStream(t).use { input.copyTo(it) } }
      t
    }
    try {
      withRetry {
        withContext(Dispatchers.IO) {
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
    } finally {
      withContext(Dispatchers.IO) { Files.deleteIfExists(tmp) }
    }
    ArtifactReference(path, "")
  } catch (e: IllegalArgumentException) {
    throw e
  } catch (e: HttpStorageException) {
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
