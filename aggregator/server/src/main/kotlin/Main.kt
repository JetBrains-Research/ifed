package org.jetbrains.ifed.aggregator.service

import org.jetbrains.ifed.aggregator.core.AggregationEngineContext
import org.jetbrains.ifed.common.std.awaitTermSignal
import org.jetbrains.ifed.common.std.requireEnv

fun main() {
    val ctx = AggregatorContext(
        temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
        port = requireEnv("PORT").toInt(),
        engine = AggregationEngineContext(
            batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
        )
    )

    AggregatorService(ctx).use { starter ->
        starter.start()
        awaitTermSignal()
    }
}
