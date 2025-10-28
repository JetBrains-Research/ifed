package org.jetbrains.ifed.artifactStorage.factory

import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage

internal class InplaceStorge : ArtifactStorage {
    override suspend fun read(ref: ArtifactReference) = ref.inplaceContent!!
    override suspend fun write(path: String, content: ByteString) = ArtifactReference(
        path = path,
        inplaceContent = content,
    )
}