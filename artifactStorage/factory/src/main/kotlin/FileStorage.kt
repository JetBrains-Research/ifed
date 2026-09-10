package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import java.io.InputStream
import java.time.Duration
import kotlin.io.path.div

class FileStorage(val spec: ArtifactStorageSpec.Fs) : ArtifactStorage {
  override val accessStorage = spec

  private fun resolveSecure(path: String): java.io.File {
    val rootCanonical = spec.rootDir.toFile().canonicalFile
    val targetFile = (spec.rootDir / path).toFile().canonicalFile
    require(targetFile.toPath().startsWith(rootCanonical.toPath())) {
      "Path traversal detected: $path escapes root directory"
    }
    return targetFile
  }

  override suspend fun read(ref: ArtifactReference): InputStream = try {
    withContext(Dispatchers.IO) {
      val targetFile = resolveSecure(ref.path)
      targetFile.inputStream()
    }
  } catch (e: Exception) {
    throw RuntimeException("Failed to read artifact from FS storage ($spec): ${ref.path}", e)
  }

  override suspend fun write(path: String, content: InputStream) = try {
    withContext(Dispatchers.IO) {
      val targetFile = resolveSecure(path)
      targetFile.parentFile.mkdirs()
      targetFile.outputStream().use { output ->
        content.copyTo(output)
      }
      ArtifactReference(path = path, checksum = "")
    }
  } catch (e: Exception) {
    throw RuntimeException("Failed to write artifact to FS storage ($spec): $path", e)
  }

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref

  override suspend fun writeAccess(path: String, duration: Duration): String {
    resolveSecure(path) // reject here, not only when the upload runs
    return path
  }
}
