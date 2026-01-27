package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReadAccess
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import java.time.Duration
import kotlin.io.path.div

class FileStorage(val spec: ArtifactStorageSpec.Fs) : ArtifactStorage {
  override val accessStorage = spec
  override suspend fun read(ref: ArtifactReference): ByteString = withContext(Dispatchers.IO) {
    val targetFile = (spec.rootDir / ref.path).toFile()
    ByteString(targetFile.readBytes())
  }

  override suspend fun write(path: String, content: ByteString) = withContext(Dispatchers.IO) {
    val targetFile = (spec.rootDir / path).toFile()
    targetFile.parentFile.mkdirs()
    targetFile.writeBytes(content.toByteArray())
    ArtifactReference(path = path, checksum = "")
  }

  override fun readAccess(ref: ArtifactReference): ArtifactReadAccess {
    throw UnsupportedOperationException("File storage does not support access tokens")
  }

  override suspend fun writeAccess(path: String, duration: Duration) = path
}
