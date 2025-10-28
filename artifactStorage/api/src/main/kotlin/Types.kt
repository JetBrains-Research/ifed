package org.jetbrains.ifed.objectStorage.api

import kotlinx.io.bytestring.ByteString
import java.nio.file.Path

enum class ArtifactContentEncoding {
    BASE64,
    RAW,
}

sealed class ArtifactStorageSpec {
    data class InPlace(
        val encoding: ArtifactContentEncoding = ArtifactContentEncoding.BASE64
    ) : ArtifactStorageSpec()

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
)

data class ArtifactGroupReference(
    val dir: String,
    val refs: List<ArtifactReference> = emptyList(),
)