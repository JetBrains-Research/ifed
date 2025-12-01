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
  data class Gcs(
    val bucketName: String,
    val projectId: String,
    val prefix: String,
    val endpoint: String,
  ) : ArtifactStorageSpec() {
    constructor() : this(
      bucketName = "",
      projectId = "",
      prefix = "",
      endpoint = GOOGLE_CLOUD_STORAGE_URL,
    )
  }

  @JsonTypeName("Fs")
  data class Fs(
    val rootDir: Path
  ) : ArtifactStorageSpec() {
    @Suppress("UNUSED_PARAMETER") // for Temporal serialization
    constructor() : this(rootDir = Path.of(""))
  }

  // todo data class Http -- for signed urls
}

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

  constructor() : this(
    path = "",
    checksum = "",
  )
}

data class ArtifactGroupReference(
  val dir: String,
  val refs: List<ArtifactReference>,
) {
  constructor() : this(
    dir = "",
    refs = emptyList(),
  )
}

enum class ArtifactReadAccessType {
  URL,
  CONTENT,
}

// todo: remove it when we'll have migrated to a new protocol
// note: it's necessary for external interactions for systems, that does not use our Storage
data class ArtifactReadAccess(
  val target: String,
  val type: ArtifactReadAccessType
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    target = "",
    type = ArtifactReadAccessType.URL
  )
}

data class ArtifactWriteAccess(
  val prefix: String,
  val resource: String,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    prefix = "",
    resource = "",
  )
}
