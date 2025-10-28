package org.jetbrains.ifed.artifactStorage.api

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import java.nio.file.Path

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "type"
)
@JsonSubTypes(
    JsonSubTypes.Type(value = ArtifactStorageSpec.InPlace::class, name = "InPlace"),
    JsonSubTypes.Type(value = ArtifactStorageSpec.Gcs::class, name = "Gcs"),
    JsonSubTypes.Type(value = ArtifactStorageSpec.File::class, name = "File")
)
sealed class ArtifactStorageSpec {
    @JsonTypeName("InPlace")
    data object InPlace : ArtifactStorageSpec()

    @JsonTypeName("Gcs")
    data class Gcs(
        val bucketName: String = "",
        val projectId: String = "",
        val prefix: String? = null,
        val emulatorEndpoint: String? = null,
    ) : ArtifactStorageSpec()

    @JsonTypeName("File")
    data class File(
        val rootDir: Path = Path.of("")
    ) : ArtifactStorageSpec()
}

data class ArtifactReference(
    val path: String = "",
    val checksum: String = "",
    val inplaceContent: String? = null,
) {
    companion object {
        fun inplaceText(text: String, path: String = "") = ArtifactReference(
            path = path,
            inplaceContent = text
        )
    }
}

data class ArtifactGroupReference(
    val dir: String = "",
    val refs: List<ArtifactReference> = emptyList(),
)