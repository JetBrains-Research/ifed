package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage

internal class InplaceStorge : ArtifactStorage {
    override suspend fun read(ref: ArtifactReference) = ByteString(ref.inplaceContent!!.toByteArray())
    override suspend fun write(path: String, content: ByteString) = ArtifactReference(
        path = path,
        inplaceContent = content.decodeToString(),
    )
}