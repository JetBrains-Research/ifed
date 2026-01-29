package org.jetbrains.ifed.artifactStorage.factory

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.requireEnv
import java.nio.file.Path

const val GOOGLE_CLOUD_STORAGE_URL = "https://storage.googleapis.com"
fun parseStorageFromEnv(): ArtifactStorageSpec? {
  val storageType = System.getenv("STORAGE_TYPE") ?: return null
  return when (storageType) {
    "gcs" -> {
      val bucketName = requireEnv("STORAGE_GCS_BUCKET")
      val projectId = requireEnv("STORAGE_GCS_PROJECT")
      val prefix = System.getenv("STORAGE_GCS_PREFIX") ?: ""
      val endpoint = System.getenv("STORAGE_GCS_ENDPOINT") ?: GOOGLE_CLOUD_STORAGE_URL
      ArtifactStorageSpec.Gcs(bucketName, projectId, prefix, endpoint)
    }

    "fs" -> {
      val rootDir = Path.of(requireEnv("STORAGE_FS_DIR"))
      ArtifactStorageSpec.Fs(rootDir = rootDir)
    }

    "http" -> {
      val endpoint = requireEnv("STORAGE_HTTP_ENDPOINT")
      ArtifactStorageSpec.Http(endpoint)
    }

    else -> throw IllegalArgumentException("Unsupported STORAGE_TYPE: $storageType")
  }
}
