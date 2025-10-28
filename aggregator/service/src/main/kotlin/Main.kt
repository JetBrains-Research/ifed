package org.jetbrains.ifed.aggregator.service

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.jetbrains.ifed.aggregator.core.AggregationEngineContext
import org.jetbrains.ifed.common.requireEnv
import org.slf4j.LoggerFactory
import sun.misc.Signal

private val log = LoggerFactory.getLogger("AggregatorMain")

private fun AggregatorContext.Companion.fromEnv() = AggregatorContext(
    temporalEndpoint = requireEnv("TEMPORAL_ENDPOINT"),
    port = requireEnv("PORT").toInt(),
    engine = AggregationEngineContext(
        batchSize = System.getenv("ENGINE_BATCH_SIZE")?.toInt() ?: 1,
    )
)

fun main() {
    log.info("Starting Aggregator")
    val ctx = AggregatorContext.fromEnv()
    val starter = AggregatorStarter(ctx)
    val shutdown = CompletableDeferred<Unit>()
    Signal.handle(Signal("TERM")) {
        shutdown.complete(Unit)
    }

    starter.start()
    runBlocking { shutdown.await() }
    starter.stop()
}
