package org.jetbrains.ifed.aggregator.engine.tff

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.flow.chunked
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.aggregator.engine.api.AggregationEngine
import org.jetbrains.tff.engine.AggregationSession
import org.slf4j.Logger
import org.slf4j.LoggerFactory

class TffAggregationEngine(private val batchSize: Int) : AggregationEngine {
    companion object {
        val log: Logger = LoggerFactory.getLogger(TffAggregationEngine::class.java)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString {
        log.info("Starting TFF aggregation with batch size: $batchSize")
        val session = AggregationSession.createFromByteArray(plan.toByteArray())
        var counter = 0
        checkpoints.consumeAsFlow().chunked(batchSize).collect { batch ->
            val checkpointBatch = batch.map { it.toByteArray() }.toTypedArray()
            session.accumulate(checkpointBatch)
            counter += batch.size
        }

        log.info("TFF aggregation completed with $counter checkpoints")
        return ByteString(session.report())
    }
}