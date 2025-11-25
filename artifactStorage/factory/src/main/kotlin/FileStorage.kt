package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.*
import java.nio.file.Path
import kotlin.io.path.div

class FileStorage(val spec: ArtifactStorageSpec.Fs) : ArtifactStorage {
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

  override fun writeAccess(path: String): ArtifactWriteAccess {
    throw UnsupportedOperationException("File storage does not support access tokens")
  }

  override fun group(prefix: String, refs: List<ArtifactReference>) = ArtifactGroupReference(
    dir = prefix,
    refs = refs.map { it.copy(path = it.path.removePrefix(prefix).removePrefix("/")) }
  )

  override fun ungroup(groupRef: ArtifactGroupReference) = groupRef.refs.map {
    it.copy(path = (Path.of(groupRef.dir) / it.path).toString())
  }.toList()
}
