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
    JsonSubTypes.Type(value = ArtifactStorageRoot.InPlace::class, name = "InPlace"),
    JsonSubTypes.Type(value = ArtifactStorageRoot.Gcs::class, name = "Gcs"),
    JsonSubTypes.Type(value = ArtifactStorageRoot.File::class, name = "File")
)
sealed class ArtifactStorageRoot {
    @JsonTypeName("InPlace")
    data object InPlace : ArtifactStorageRoot()

    @JsonTypeName("Gcs")
    data class Gcs(
        val bucketName: String = "",
        val projectId: String = "",
        val prefix: String? = null,
        val emulatorEndpoint: String? = null,
    ) : ArtifactStorageRoot() {
        fun uri(ref: ArtifactReference): String {
            val host = emulatorEndpoint ?: "https://storage.googleapis.com"
            val prefix = prefix ?: ""
            return URI("$host/$bucketName/$prefix/${ref.path}").normalize().toString()
        }
    }

    @JsonTypeName("File")
    data class File(
        val rootDir: Path = Path.of("")
    ) : ArtifactStorageRoot() {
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