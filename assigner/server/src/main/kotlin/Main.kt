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
  val longPollTimeout = durationEnv("IFED_LONG_POLL_TIMEOUT_SEC", 600)
  val responseWriteTimeoutSeconds = System.getenv("IFED_RESPONSE_WRITE_TIMEOUT_SEC")?.toIntOrNull()
    ?: (longPollTimeout.seconds + 60).toInt()
  val ctx = AssignerContext(
    temporalEndpoint = requireEnv("IFED_TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tls = TlsContext.fromEnv(),
    coreContext = AssignerCoreContext(
      longPollTimeout = longPollTimeout,
      pollerInterval = durationEnv("IFED_POLLER_INTERVAL_SEC", 2),
      contributionSizeLimitMb = System.getenv("IFED_CONTRIBUTION_SIZE_LIMIT_MB")?.toLong() ?: 100L,
      accessTtl = durationEnv("IFED_ACCESS_TTL_MINUTES", 15, ChronoUnit.MINUTES),
    ),
    dependencies = DependencyConfig(
      storageSpec = depsStorage,
    ),
    responseWriteTimeoutSeconds = responseWriteTimeoutSeconds,
    peersDns = System.getenv("IFED_ASSIGNER_PEERS_DNS"),
  )

  AssignerService(ctx).use {
    it.start()
    awaitTermSignal()
  }
}

private fun parseDepsStorageFromEnv(): ArtifactStorageSpec? {
  val type = System.getenv("IFED_DEPS_STORAGE_TYPE") ?: return null
  return when (type) {
    "gcs" -> ArtifactStorageSpec.Gcs(
      bucketName = requireEnv("IFED_DEPS_GCS_BUCKET"),
      projectId = requireEnv("IFED_DEPS_GCS_PROJECT"),
      prefix = "",
      endpoint = System.getenv("IFED_DEPS_GCS_ENDPOINT") ?: "https://storage.googleapis.com",
    )
    else -> error("Unsupported IFED_DEPS_STORAGE_TYPE: $type")
  }
}
