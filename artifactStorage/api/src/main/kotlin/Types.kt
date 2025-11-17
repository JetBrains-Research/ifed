package org.jetbrains.ifed.artifactStorage.api

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import java.nio.file.Path

const val GOOGLE_CLOUD_STORAGE_URL = "https://storage.googleapis.com"

@JsonTypeInfo(
  use = JsonTypeInfo.Id.NAME,
  include = JsonTypeInfo.As.PROPERTY,
  property = "type"
)
@JsonSubTypes(
  JsonSubTypes.Type(value = ArtifactStorageSpec.InPlace::class, name = "InPlace"),
  JsonSubTypes.Type(value = ArtifactStorageSpec.Gcs::class, name = "Gcs"),
  JsonSubTypes.Type(value = ArtifactStorageSpec.Fs::class, name = "File")
)
sealed class ArtifactStorageSpec {
  companion object

  @JsonTypeName("InPlace")
  data object InPlace : ArtifactStorageSpec()

  @JsonTypeName("Gcs")
  data class Gcs(
    val bucketName: String = "",
    val projectId: String = "",
    val prefix: String = "",
    val endpoint: String = GOOGLE_CLOUD_STORAGE_URL,
  ) : ArtifactStorageSpec()

  @JsonTypeName("Fs")
  data class Fs(
    val rootDir: Path = Path.of("")
  ) : ArtifactStorageSpec()
}

data class ArtifactReference(
  val path: String = "",
  val checksum: String = "",
  val inplaceContent: String? = null, // todo: remove, store data in path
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

// todo: after migrating to self-made client, drop it in favor of ArtifactStorageSpec
enum class ArtifactReadAccessType {
  URL,
  CONTENT,
}

// note: it's necessary for external interactions for systems, that does not use our Storage
data class ArtifactReadAccess(
  val target: String = "",
  val type: ArtifactReadAccessType = ArtifactReadAccessType.URL
)

data class ArtifactWriteAccess(
  val prefix: String = "",
  val resource: String = "",
)
