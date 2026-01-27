package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import java.nio.file.Path
import java.time.Duration

interface ArtifactStorage {
  // todo: replace ByteString with InputStream/OutputStream

  // kind = http, ArtifactReference.type = file/gcp/http?
  suspend fun read(ref: ArtifactReference): ByteString
  suspend fun write(path: String, content: ByteString): ArtifactReference

  val accessStorage: ArtifactStorageSpec

  // todo suspend
  // suspend fun readAccess(ref: ArtifactReference, duration: Duration): ArtifactReference
  fun readAccess(ref: ArtifactReference): ArtifactReadAccess
  suspend fun writeAccess(path: String, duration: Duration): String

  suspend fun write(url: String, path: String, content: ByteString) = write(url, content).copy(path = path)

  suspend fun download(source: ArtifactReference, target: Path): Path {
    val content = read(source)
    val targetFile = target.toFile()
    if (targetFile.exists()) {
      targetFile.delete()
    }

    withContext(Dispatchers.IO) {
      targetFile.parentFile.mkdirs()
      targetFile.createNewFile()
    }

    targetFile.writeBytes(content.toByteArray())
    return targetFile.toPath()
  }

  suspend fun upload(source: Path, target: String): ArtifactReference {
    val srcFile = source.toFile()
    val content = if (srcFile.exists()) srcFile.readBytes() else ByteArray(0)
    return write(target, ByteString(content))
  }
}
