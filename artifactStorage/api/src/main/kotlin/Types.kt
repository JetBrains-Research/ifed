package org.jetbrains.ifed.artifactStorage.api

import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.encodeToByteString
import java.nio.file.Path

sealed class ArtifactStorageSpec {
    data object InPlace : ArtifactStorageSpec()

    data class Gcs(
        val bucketName: String,
        val projectId: String,
        val prefix: String? = null,
        val emulatorEndpoint: String? = null,
    ) : ArtifactStorageSpec()

    data class File(
        val rootDir: Path
    ) : ArtifactStorageSpec()
}

data class ArtifactReference(
    val path: String,
    val checksum: String = "",
    val inplaceContent: ByteString? = null,
) {
    companion object {
        fun inplaceText(text: String, path: String = "") = ArtifactReference(
            path = path,
            inplaceContent = text.encodeToByteString()
        )
    }
}

data class ArtifactGroupReference(
    val dir: String,
    val refs: List<ArtifactReference> = emptyList(),
)