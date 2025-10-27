package org.jetbrains.ifed.objectStorage.api

import kotlinx.io.bytestring.ByteString

sealed class ArtefactStorage {
    data class InPlace(
        val encoding: String = "b64"
    ) : ArtefactStorage()

    data class Gcs(
        val bucketName: String,
        val projectId: String,
        val prefix: String? = null,
        val emulatorEndpoint: String? = null,
    ) : ArtefactStorage()

    data class File(
        val path: String
    ) : ArtefactStorage()
}

data class ArtefactReference(
    val path: String,
    val checksum: String = "",
    val inplaceContent: ByteString? = null,
)

data class ArtefactGroupReference(
    val dir: String,
    val refs: List<ArtefactReference> = emptyList(),
)