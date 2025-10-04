package org.jetbrains.ifed.aggregator

import com.google.protobuf.Parser
import com.google.pubsub.v1.SubscriptionName
import com.google.pubsub.v1.TopicName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withContext
import org.jetbrains.aggregator.api.*
import org.jetbrains.ifed.aggregator.engine.json.JsonAggregationEngine
import org.jetbrains.ifed.common.map
import org.jetbrains.ifed.pubsub.gcp.GcpChannel
import org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.slf4j.LoggerFactory

class AggregationProcess(ctx: AggregationContext) : AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(AggregationProcess::class.java)
    }

    private val statusTopicName = TopicName.of(ctx.projectId, ctx.statusTopicId)
    private val requestSubscriptionName = SubscriptionName.of(ctx.projectId, ctx.requestSubId)
    private val parser: Parser<AggregationRequest> = AggregationRequest.parser()
    private val channel = ctx.pubsubEndpoint?.let { GcpChannel(it) }
    private val requestStream = GcpReceiver(requestSubscriptionName, ctx.userAgent, parser, channel, ctx.concurrency)
    private val statusStream = GcpSender<AggregationStatus>(statusTopicName, ctx.userAgent, channel)
    private val location = LocationAccessor()

    private val engines = arrayOf(
        JsonAggregationEngine() // AggregationEngine.Type.JSON = 0
    )

    suspend fun run() = requestStream.flow()
        .buffer()
        .collect { req ->
            withContext(NonCancellable) {
                log.debug("[Aggregator] Received request: {}", req.msg.requestId)
                val status = aggregate(req.msg)
                log.debug("[Aggregator] Sending response: {}", status)
                try {
                    statusStream.send(status)
                    req.ack()
                } catch (t: Throwable) {
                    log.error("Failed to send aggregation status for request '{}'. Postponed", req.msg.requestId, t)
                    req.nack()
                }
            }
        }

    override fun close() {
        requestStream.close()
        statusStream.close()
        channel?.close()
    }

    private suspend fun aggregate(req: AggregationRequest) = try {
        val engine = engines.getOrNull(req.engine.type.number)
        assert(engine != null) { "Unknown engine type: ${req.engine.type}" }
        val plan = location.read(req.plan)
        val checkpoints = location.read(req.checkpoints).map { it.content }
        val result = engine!!.aggregate(plan, checkpoints)
        aggregationStatus {
            requestId = req.requestId
            success = aggregationSuccess {
                aggregatedCheckpoint = location {
                    root = locationRoot { inplace = LocationRoot.InPlace.getDefaultInstance() }
                    target = result
                }
            }
        }
    } catch (t: Throwable) {
        log.error("Failed to process request {}", req.requestId, t)
        aggregationStatus {
            requestId = req.requestId
            error = aggregationError {
                reason = "Failed to process request: ${t.message}"
            }
        }
    }
}