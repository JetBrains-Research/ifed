package org.jetbrains.ifed.aggregator.service

import org.jetbrains.ifed.aggregator.core.AggregationEngineContext
import org.jetbrains.ifed.common.std.Term
import org.jetbrains.ifed.common.std.requireEnv
import org.slf4j.LoggerFactory

private fun AggregatorContext.Companion.fromEnv() = AggregatorContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    engine = AggregationEngineContext(
        batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
    )
)

fun main() {
    LoggerFactory.getLogger("AggregatorMain").info("Starting Aggregator")
    val ctx = AggregatorContext.fromEnv()
    val term = Term()
    AggregatorService(ctx).use { starter ->
        starter.start()
        term.await()
    }
}
