package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.durationEnv
import org.jetbrains.ifed.common.std.requireEnv
import java.time.temporal.ChronoUnit

fun main() {
  val ctx = AssignerContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    tlsCertPath = System.getenv("TEMPORAL_TLS_CERT"),
    tlsKeyPath = System.getenv("TEMPORAL_TLS_KEY"),
    tlsCaPath = System.getenv("TEMPORAL_TLS_CA"),
    coreContext = AssignerCoreContext(
      agentPollInterval = durationEnv("AGENT_POLL_INTERVAL_SEC", 30),
      contributionSizeLimitMb = System.getenv("CONTRIBUTION_SIZE_LIMIT_MB")?.toLong() ?: 100L,
      accessTtl = durationEnv("ACCESS_TTL_MINUTES", 15, ChronoUnit.MINUTES),
    ),
  )

  AssignerService(ctx).use {
    it.start()
    awaitTermSignal()
  }
}
