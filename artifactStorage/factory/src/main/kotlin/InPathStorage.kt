package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import org.jetbrains.ifed.artifactStorage.api.*

internal class InPathStorge : ArtifactStorage {
  val spec = ArtifactStorageSpec.InPath
  override suspend fun read(ref: ArtifactReference) = ByteString(ref.path.toByteArray())
  override suspend fun write(path: String, content: ByteString) = ArtifactReference(
    path = content.decodeToString(),
    checksum = ""
  )

  override fun readAccess(ref: ArtifactReference) = ArtifactReadAccess(
    type = ArtifactReadAccessType.CONTENT,
    target = ref.path
  )

  override fun writeAccess(path: String): ArtifactWriteAccess {
    throw UnsupportedOperationException("Inplace storage does not support access tokens")
  }
  
  override fun ungroup(groupRef: ArtifactGroupReference) = groupRef.refs.map { it.copy(path = it.path) }.toList()

  override fun group(prefix: String, refs: List<ArtifactReference>) = ArtifactGroupReference(dir = "", refs = refs)
}
