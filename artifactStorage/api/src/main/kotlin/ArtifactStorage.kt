package org.jetbrains.ifed.artifactStorage.api

import java.nio.file.Path
import java.time.Duration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString

interface ArtifactStorage : AutoCloseable {
  // todo: replace ByteString with InputStream/OutputStream
  val accessStorage: ArtifactStorageSpec
  suspend fun read(ref: ArtifactReference): ByteString
  suspend fun write(path: String, content: ByteString): ArtifactReference
  suspend fun readAccess(ref: ArtifactReference, duration: Duration): ArtifactReference
  suspend fun writeAccess(path: String, duration: Duration): String

  suspend fun write(storagePath: String, refPath: String, content: ByteString) = write(storagePath, content).copy(path = refPath)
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

  override fun close() {}
}
