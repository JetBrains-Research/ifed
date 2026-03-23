package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.parseStorageFromEnv
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.durationEnv
import org.jetbrains.ifed.common.std.requireEnv
import org.jetbrains.ifed.common.worker.TlsContext
import java.time.temporal.ChronoUnit

fun main() {
  val storage = parseStorageFromEnv() ?: error("Storage configuration is required")
  val depsStorage = parseDepsStorageFromEnv() ?: storage
  val ctx = AssignerContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    coreContext = AssignerCoreContext(
      agentPollInterval = durationEnv("AGENT_POLL_INTERVAL_SEC", 30),
      contributionSizeLimitMb = System.getenv("CONTRIBUTION_SIZE_LIMIT_MB")?.toLong() ?: 100L,
      accessTtl = durationEnv("ACCESS_TTL_MINUTES", 15, ChronoUnit.MINUTES),
    ),
    dependencies = DependencyConfig(
      storageSpec = depsStorage,
    ),
  )

  AssignerService(ctx).use {
    it.start()
    awaitTermSignal()
  }
}

private fun parseDepsStorageFromEnv(): ArtifactStorageSpec? {
  val type = System.getenv("DEPS_STORAGE_TYPE") ?: return null
  return when (type) {
    "gcs" -> ArtifactStorageSpec.Gcs(
      bucketName = requireEnv("DEPS_GCS_BUCKET"),
      projectId = requireEnv("DEPS_GCS_PROJECT"),
      prefix = "",
      endpoint = System.getenv("DEPS_GCS_ENDPOINT") ?: "https://storage.googleapis.com",
    )
    else -> error("Unsupported DEPS_STORAGE_TYPE: $type")
  }
}
