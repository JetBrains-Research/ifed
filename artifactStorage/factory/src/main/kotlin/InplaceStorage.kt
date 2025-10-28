package org.jetbrains.ifed.objectStorage.factory

import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.encodeToByteString
import org.jetbrains.ifed.objectStorage.api.ArtifactContentEncoding
import org.jetbrains.ifed.objectStorage.api.ArtifactReference
import org.jetbrains.ifed.objectStorage.api.ArtifactStorage
import org.jetbrains.ifed.objectStorage.api.ArtifactStorageSpec
import kotlin.io.encoding.Base64

internal class InplaceStorge(private val spec: ArtifactStorageSpec.InPlace) : ArtifactStorage {
    override suspend fun read(ref: ArtifactReference) = decode(ref.inplaceContent!!)
    override suspend fun write(path: String, content: ByteString) = ArtifactReference(
        path = path,
        inplaceContent = encode(content),
    )

    private fun encode(outerContent: ByteString): ByteString = when (spec.encoding) {
        ArtifactContentEncoding.BASE64 -> Base64.encode(outerContent.toByteArray()).encodeToByteString()
        ArtifactContentEncoding.RAW -> outerContent
    }

    private fun decode(inplaceContent: ByteString): ByteString = when (spec.encoding) {
        ArtifactContentEncoding.BASE64 -> ByteString(Base64.decode(inplaceContent.toByteArray()))
        ArtifactContentEncoding.RAW -> inplaceContent
    }
}