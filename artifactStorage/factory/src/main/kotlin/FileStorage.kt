package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import java.time.Duration
import kotlin.io.path.div

class FileStorage(val spec: ArtifactStorageSpec.Fs) : ArtifactStorage {
  override val accessStorage = spec
  override suspend fun read(ref: ArtifactReference) = try {
    withContext(Dispatchers.IO) {
      val targetFile = (spec.rootDir / ref.path).toFile()
      ByteString(targetFile.readBytes())
    }
  } catch (e: Exception) {
    throw RuntimeException("Failed to read artifact from FS storage ($spec): ${ref.path}", e)
  }

  override suspend fun write(path: String, content: ByteString) = try {
    withContext(Dispatchers.IO) {
      val targetFile = (spec.rootDir / path).toFile()
      targetFile.parentFile.mkdirs()
      targetFile.writeBytes(content.toByteArray())
      ArtifactReference(path = path, checksum = "")
    }
  } catch (e: Exception) {
    throw RuntimeException("Failed to write artifact to FS storage ($spec): $path", e)
  }

  override suspend fun readAccess(ref: ArtifactReference, duration: Duration) = ref
  override suspend fun writeAccess(path: String, duration: Duration) = path
}
