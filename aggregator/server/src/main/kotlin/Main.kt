package org.jetbrains.ifed.aggregator.service

import org.jetbrains.ifed.aggregator.core.ExecutionEngineContext
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv

fun main() {
  val ctx = ExecutionContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    engine = ExecutionEngineContext(
      artifactStorageMirror = System.getenv("ARTIFACT_STORAGE_MIRROR"),
      batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
    )
  )

  ExecutorService(ctx).use { starter ->
    starter.start()
    awaitTermSignal()
  }
}
