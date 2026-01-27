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
  JsonSubTypes.Type(value = ArtifactStorageSpec.Gcs::class, name = "Gcs"),
  JsonSubTypes.Type(value = ArtifactStorageSpec.Fs::class, name = "Fs")
)
sealed class ArtifactStorageSpec {
  companion object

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

  @JsonTypeName("Http")
  @NoArg
  object Http : ArtifactStorageSpec()
}

@NoArg
data class ArtifactReference(
  val path: String,
  val checksum: String,
)

enum class ArtifactAccessType {
  FILE,
  URL,
}

@NoArg
data class ArtifactReadAccess(
  val uri: String,
  val type: ArtifactAccessType,
  val checksum: String,
)

@NoArg
data class ArtifactWriteAccess(
  val path: String
)
