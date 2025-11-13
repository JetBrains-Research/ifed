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
  JsonSubTypes.Type(value = ArtifactStorageType.Fs::class, name = "File")
)
sealed class ArtifactStorageType {
  abstract fun resolve(refPath: String): String

  @JsonTypeName("InPlace")
  data object InPlace : ArtifactStorageType() {
    override fun resolve(refPath: String): String = "[inplace]"
  }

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

    override fun resolve(refPath: String): String {
      val hostPrefix = hostPrefix()
      return URI("$hostPrefix/${refPath}").normalize().toString()
    }
  }

  @JsonTypeName("Fs")
  data class Fs(
    val rootDir: Path = Path.of("")
  ) : ArtifactStorageType() {
    override fun resolve(refPath: String): String = rootDir.resolve(refPath).toString()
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
