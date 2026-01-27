package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReadAccess
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import java.io.ByteArrayInputStream
import java.net.HttpURLConnection
import java.net.URI
import java.time.Duration

class HttpStorage : ArtifactStorage {
  override suspend fun read(ref: ArtifactReference): ByteString {
    return withContext(Dispatchers.IO) {
      URI(ref.path).toURL().openStream().use {
        ByteString(it.readBytes())
      }
    }
  }

  override suspend fun write(path: String, content: ByteString): ArtifactReference {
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

    return ArtifactReference(path, "")
  }

  override val accessStorage = ArtifactStorageSpec.Http

  override fun readAccess(ref: ArtifactReference): ArtifactReadAccess {
    TODO("Not yet implemented")
  }

  override suspend fun writeAccess(path: String, duration: Duration) = path
}
