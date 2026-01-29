package org.jetbrains.ifed.artifactStorage.api

import com.fasterxml.jackson.annotation.JsonSubTypes
import com.fasterxml.jackson.annotation.JsonTypeInfo
import com.fasterxml.jackson.annotation.JsonTypeName
import org.jetbrains.ifed.common.std.NoArg
import java.net.URI
import java.nio.file.Path

@JsonTypeInfo(
  use = JsonTypeInfo.Id.NAME,
  include = JsonTypeInfo.As.PROPERTY,
  property = "type"
)
@JsonSubTypes(
  JsonSubTypes.Type(value = ArtifactStorageSpec.Gcs::class, name = "Gcs"),
  JsonSubTypes.Type(value = ArtifactStorageSpec.Fs::class, name = "Fs"),
  JsonSubTypes.Type(value = ArtifactStorageSpec.Http::class, name = "Http"),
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
  data class Http(
    val endpoint: String,
    val hostHeader: String? = null,
  ) : ArtifactStorageSpec()
}

fun ArtifactStorageSpec.withOverride(override: ArtifactStorageSpec?): ArtifactStorageSpec {
  if (override == null) return this
  return when {
    // it's for supporting sign urls in GCS emulator and docker compose
    this is ArtifactStorageSpec.Http && override is ArtifactStorageSpec.Http -> {
      val uri = URI(this.endpoint)
      val originalHost = if (uri.port > 0) "${uri.host}:${uri.port}" else uri.host
      ArtifactStorageSpec.Http(endpoint = override.endpoint, hostHeader = originalHost)
    }
    else -> this
  }
}

@NoArg
data class ArtifactReference(
  val path: String,
  val checksum: String,
)
