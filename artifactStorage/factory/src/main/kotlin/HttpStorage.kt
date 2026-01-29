package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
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
    private val httpClient = HttpClient.newBuilder().build()
  }

  override suspend fun read(ref: ArtifactReference) = try {
    val url = spec.endpoint + ref.path
    withContext(Dispatchers.IO) {
      val requestBuilder = HttpRequest.newBuilder()
        .uri(URI(url))
        .GET()
      spec.hostHeader?.let { requestBuilder.header("Host", it) }
      val response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofByteArray())
      if (response.statusCode() !in 200..299) {
        throw RuntimeException("Download from $url failed with code ${response.statusCode()}")
      }
      ByteString(response.body())
    }
  } catch (e: Exception) {
    throw RuntimeException("Failed to read artifact from HTTP storage: ${ref.path}", e)
  }

  override suspend fun write(path: String, content: ByteString) = try {
    val url = spec.endpoint + path
    withContext(Dispatchers.IO) {
      val requestBuilder = HttpRequest.newBuilder()
        .uri(URI(url))
        .PUT(HttpRequest.BodyPublishers.ofByteArray(content.toByteArray()))
        .header("Content-Type", "application/octet-stream")
      spec.hostHeader?.let { requestBuilder.header("Host", it) }
      val response = httpClient.send(requestBuilder.build(), HttpResponse.BodyHandlers.ofString())
      if (response.statusCode() !in 200..299) {
        throw RuntimeException("Upload to $url failed with code ${response.statusCode()}: ${response.body()}")
      }
    }
    ArtifactReference(path, "")
  } catch (e: Exception) {
    throw RuntimeException("Failed to write artifact to HTTP storage ($spec): $path", e)
  }

  override val accessStorage = spec

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref

  override suspend fun writeAccess(path: String, duration: Duration) = path
}
