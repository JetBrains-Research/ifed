package org.jetbrains.ifed.artifactStorage.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.requireEnv
import java.nio.file.Path

const val GOOGLE_CLOUD_STORAGE_URL = "https://storage.googleapis.com"
fun parseStorageFromEnv(): ArtifactStorageSpec? {
  val storageType = System.getenv("IFED_STORAGE_TYPE") ?: return null
  return when (storageType) {
    "gcs" -> {
      val bucketName = requireEnv("IFED_STORAGE_GCS_BUCKET")
      val projectId = requireEnv("IFED_STORAGE_GCS_PROJECT")
      val prefix = System.getenv("IFED_STORAGE_GCS_PREFIX") ?: ""
      val endpoint = System.getenv("IFED_STORAGE_GCS_ENDPOINT") ?: GOOGLE_CLOUD_STORAGE_URL
      ArtifactStorageSpec.Gcs(bucketName, projectId, prefix, endpoint)
    }

    "fs" -> {
      val rootDir = Path.of(requireEnv("IFED_STORAGE_FS_DIR"))
      ArtifactStorageSpec.Fs(rootDir = rootDir)
    }

    "http" -> {
      val endpoint = requireEnv("IFED_STORAGE_HTTP_ENDPOINT")
      ArtifactStorageSpec.Http(endpoint)
    }

    else -> throw IllegalArgumentException("Unsupported IFED_STORAGE_TYPE: $storageType")
  }
}
