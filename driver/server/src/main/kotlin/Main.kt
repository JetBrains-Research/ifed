package org.jetbrains.ifed.driver.service

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.durationEnv
import org.jetbrains.ifed.common.std.requireEnv
import java.nio.file.Path
import java.time.temporal.ChronoUnit

fun main() {
  val storageType = System.getenv("ARTIFACT_STORAGE_TYPE") ?: "fs"

  val (internalStorageSpec, externalStorageSpec) = when (storageType) {
    "gcs" -> {
      val bucketName = requireEnv("GCS_BUCKET_NAME")
      val projectId = requireEnv("GCS_PROJECT_ID")
      val prefix = System.getenv("GCS_PREFIX") ?: ""
      val internalEndpoint = requireEnv("GCS_ENDPOINT")
      val externalEndpoint = System.getenv("GCS_ENDPOINT_EXTERNAL") ?: internalEndpoint
      val internal = ArtifactStorageSpec.Gcs(
        bucketName = bucketName,
        projectId = projectId,
        prefix = prefix,
        endpoint = internalEndpoint
      )
      val external = ArtifactStorageSpec.Gcs(
        bucketName = bucketName,
        projectId = projectId,
        prefix = prefix,
        endpoint = externalEndpoint
      )
      Pair(internal, external)
    }

    "fs" -> {
      val rootDir = Path.of(System.getenv("ARTIFACT_STORAGE_ROOT_DIR") ?: "/tmp/ifed-storage")
      val spec = ArtifactStorageSpec.Fs(rootDir = rootDir)
      Pair(spec, spec)
    }

    else -> throw IllegalArgumentException("Unsupported ARTIFACT_STORAGE_TYPE: $storageType")
  }

  val ctx = DriverContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tlsCertPath = System.getenv("TEMPORAL_TLS_CERT"),
    tlsKeyPath = System.getenv("TEMPORAL_TLS_KEY"),
    tlsCaPath = System.getenv("TEMPORAL_TLS_CA"),
    temporalUiUrl = System.getenv("TEMPORAL_UI_URL"),
    internalStorageSpec = internalStorageSpec,
    externalStorageSpec = externalStorageSpec,
    signedUrlTTL = durationEnv("SIGNEDURL_TTL_MINUTES", 15, ChronoUnit.MINUTES)
  )

  DriverService(ctx).use {
    it.start()
    awaitTermSignal()
  }
}
