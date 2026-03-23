package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import java.io.InputStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

class HttpStorage(private val spec: ArtifactStorageSpec.Http) : ArtifactStorage {
  companion object {
    init {
      System.setProperty("jdk.httpclient.allowRestrictedHeaders", "host")
    }
    private val httpClient = HttpClient.newBuilder()
      .followRedirects(HttpClient.Redirect.NORMAL)
      .build()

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
  }

  override suspend fun read(ref: ArtifactReference): InputStream = try {
    val uri = validateAndResolvePath(spec.endpoint, ref.path)
    withContext(Dispatchers.IO) {
      val requestBuilder = HttpRequest.newBuilder()
        .uri(uri)
        .GET()
      spec.hostHeader?.let { requestBuilder.header("Host", it) }
      val response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofInputStream())
      if (response.statusCode() !in 200..299) {
        throw RuntimeException("Download from $uri failed with code ${response.statusCode()}")
      }
      response.body()
    }
  } catch (e: IllegalArgumentException) {
    throw e
  } catch (e: Exception) {
    throw RuntimeException("Failed to read artifact from HTTP storage: ${ref.path}", e)
  }

  override suspend fun write(path: String, content: InputStream) = try {
    val uri = validateAndResolvePath(spec.endpoint, path)
    withContext(Dispatchers.IO) {
      val requestBuilder = HttpRequest.newBuilder()
        .uri(uri)
        .PUT(HttpRequest.BodyPublishers.ofInputStream { content })
        .header("Content-Type", "application/octet-stream")
      spec.hostHeader?.let { requestBuilder.header("Host", it) }
      val response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString())
      if (response.statusCode() !in 200..299) {
        throw RuntimeException("Upload to $uri failed with code ${response.statusCode()}: ${response.body()}")
      }
    }
    ArtifactReference(path, "")
  } catch (e: IllegalArgumentException) {
    throw e
  } catch (e: Exception) {
    throw RuntimeException("Failed to write artifact to HTTP storage ($spec): $path", e)
  }

  override val accessStorage = spec

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref

  override suspend fun writeAccess(path: String, duration: Duration) = path
}
