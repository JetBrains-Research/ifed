package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.time.Duration

class HttpStorage(spec: ArtifactStorageSpec.Http) : ArtifactStorage {
  override suspend fun read(ref: ArtifactReference) = try {
    withContext(Dispatchers.IO) {
      URI(ref.path).toURL().openStream().use {
        ByteString(it.readBytes())
      }
    }
  } catch (e: Exception) {
    throw RuntimeException("Failed to read artifact from HTTP storage: ${ref.path}", e)
  }

  override suspend fun write(path: String, content: ByteString) = try {
    val stream = ByteArrayInputStream(content.toByteArray())
    val connection = withContext(Dispatchers.IO) { URI(path).toURL().openConnection() } as HttpURLConnection
    connection.requestMethod = "PUT"
    connection.doOutput = true
    connection.setRequestProperty("Content-Type", "application/octet-stream")
    connection.outputStream.use {
      stream.copyTo(it)
    }

    val responseCode = connection.responseCode
    if (responseCode !in 200..299) {
      throw RuntimeException("Upload failed with response code: $responseCode")
    }

    ArtifactReference(path, "")
  } catch (e: Exception) {
    throw RuntimeException("Failed to write artifact to HTTP storage: $path", e)
  }

  override val accessStorage = spec

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref

  override suspend fun writeAccess(path: String, duration: Duration) = path
}
