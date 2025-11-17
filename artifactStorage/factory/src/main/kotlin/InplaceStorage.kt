package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import org.jetbrains.ifed.artifactStorage.api.*

internal class InplaceStorge : ArtifactStorage {
  val spec = ArtifactStorageSpec.InPlace
  override suspend fun read(ref: ArtifactReference) = ByteString(ref.inplaceContent!!.toByteArray())
  override suspend fun write(path: String, content: ByteString) = ArtifactReference(
    path = path,
    inplaceContent = content.decodeToString(),
  )

  override fun readAccess(ref: ArtifactReference) = ArtifactReadAccess(
    type = ArtifactReadAccessType.CONTENT,
    target = ref.inplaceContent!!
  )

  override fun writeAccess(ref: ArtifactReference): ArtifactWriteAccess {
    throw UnsupportedOperationException("Inplace storage does not support access tokens")
  }
}
