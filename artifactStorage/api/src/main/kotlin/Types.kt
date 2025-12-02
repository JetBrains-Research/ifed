package org.jetbrains.ifed.artifactStorage.api

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import org.jetbrains.ifed.common.std.NoArg
import java.nio.file.Path

const val GOOGLE_CLOUD_STORAGE_URL = "https://storage.googleapis.com"

@JsonTypeInfo(
  use = JsonTypeInfo.Id.NAME,
  include = JsonTypeInfo.As.PROPERTY,
  property = "type"
)
@JsonSubTypes(
  JsonSubTypes.Type(value = ArtifactStorageSpec.InPath::class, name = "InPath"),
  JsonSubTypes.Type(value = ArtifactStorageSpec.Gcs::class, name = "Gcs"),
  JsonSubTypes.Type(value = ArtifactStorageSpec.Fs::class, name = "File")
)
sealed class ArtifactStorageSpec {
  companion object

  @JsonTypeName("Unknown")
  data object Unknown : ArtifactStorageSpec()

  @JsonTypeName("InPath")
  data object InPath : ArtifactStorageSpec() // todo: remove?

  @JsonTypeName("Gcs")
  @NoArg
  data class Gcs(
    val bucketName: String,
    val projectId: String,
    val prefix: String,
    val endpoint: String,
  ) : ArtifactStorageSpec()

  @JsonTypeName("Fs")
  @NoArg
  data class Fs(
    val rootDir: Path
  ) : ArtifactStorageSpec()

  // todo data class Http -- for signed urls
}

@NoArg
data class ArtifactReference(
  val path: String,
  val checksum: String,
) {
  companion object {
    fun inplaceText(text: String) = ArtifactReference(
      path = text,
      checksum = "",
    )
  }
}

@NoArg
data class ArtifactGroupReference(
  val dir: String,
  val refs: List<ArtifactReference>,
)

enum class ArtifactReadAccessType {
  URL,
  CONTENT,
}

// todo: remove it when we'll have migrated to a new protocol
// note: it's necessary for external interactions for systems, that does not use our Storage
@NoArg
data class ArtifactReadAccess(
  val target: String,
  val type: ArtifactReadAccessType
)

@NoArg
data class ArtifactWriteAccess(
  val prefix: String,
  val resource: String,
)
