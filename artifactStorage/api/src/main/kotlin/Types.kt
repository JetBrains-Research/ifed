package org.jetbrains.ifed.artifactStorage.api

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import java.net.URI
import java.nio.file.Path

@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.PROPERTY,
    property = "type"
)
@JsonSubTypes(
    JsonSubTypes.Type(value = ArtifactStorageType.InPlace::class, name = "InPlace"),
    JsonSubTypes.Type(value = ArtifactStorageType.Gcs::class, name = "Gcs"),
    JsonSubTypes.Type(value = ArtifactStorageType.File::class, name = "File")
)
sealed class ArtifactStorageType {
    @JsonTypeName("InPlace")
    data object InPlace : ArtifactStorageType()

    @JsonTypeName("Gcs")
    data class Gcs(
        val bucketName: String = "",
        val projectId: String = "",
        val prefix: String? = null,
        val emulatorEndpoint: String? = null,
    ) : ArtifactStorageType() {
        fun hostPrefix(): String {
            val host = emulatorEndpoint ?: "https://storage.googleapis.com"
            val prefix = prefix ?: ""
            return URI("$host/$bucketName/$prefix").normalize().toString().removeSuffix("/")
        }

        fun uri(ref: ArtifactReference): String {
            val hostPrefix = hostPrefix()
            return URI("$hostPrefix/${ref.path}").normalize().toString()
        }
    }

    @JsonTypeName("File")
    data class File(
        val rootDir: Path = Path.of("")
    ) : ArtifactStorageType() {
        fun absPath(ref: ArtifactReference): Path = rootDir.resolve(ref.path)
    }
}

data class ArtifactReference(
    val path: String = "",
    val checksum: String = "",
    val inplaceContent: String? = null,
) {
    companion object {
        fun inplaceText(text: String) = ArtifactReference(
            inplaceContent = text
        )
    }
}

data class ArtifactGroupReference(
    val dir: String = "",
    val refs: List<ArtifactReference> = emptyList(),
)