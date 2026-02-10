package org.jetbrains.ifed.artifactStorage.api

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.InputStream
import java.nio.file.Path
import java.time.Duration

interface ArtifactStorage : AutoCloseable {
  val accessStorage: ArtifactStorageSpec
  suspend fun read(ref: ArtifactReference): InputStream
  suspend fun write(path: String, content: InputStream): ArtifactReference
  suspend fun readAccess(ref: ArtifactReference, duration: Duration): ArtifactReference
  suspend fun writeAccess(path: String, duration: Duration): String
  /*suspend fun write(storagePath: String, refPath: String, content: InputStream) =
    write(storagePath, content).copy(path = refPath)*/

  suspend fun download(source: ArtifactReference, target: Path): Path {
    val targetFile = target.toFile()
    if (targetFile.exists()) {
      targetFile.delete()
    }

    withContext(Dispatchers.IO) {
      targetFile.parentFile.mkdirs()
      targetFile.createNewFile()
      read(source).use { input ->
        targetFile.outputStream().use { output ->
          input.copyTo(output)
        }
      }
    }

    return targetFile.toPath()
  }

  suspend fun upload(source: Path, target: String): ArtifactReference {
    val srcFile = source.toFile()
    return withContext(Dispatchers.IO) {
      if (srcFile.exists()) {
        srcFile.inputStream().use { write(target, it) }
      } else {
        write(target, ByteArray(0).inputStream())
      }
    }
  }

  override fun close() {}
}
