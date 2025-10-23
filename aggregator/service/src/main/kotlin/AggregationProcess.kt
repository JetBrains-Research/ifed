package org.jetbrains.ifed.aggregator.service

import com.google.protobuf.Parser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.aggregator.api.proto.*
import org.jetbrains.ifed.common.map
import org.jetbrains.ifed.objectStorage.factory.createObjectStorage
import org.jetbrains.ifed.pubsub.gcp.GcpChannel
import org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.slf4j.LoggerFactory

// todo: rewrite using temporal worker and aggregation activity
class AggregationProcess(ctx: AggregationContext) : AutoCloseable {
    companion object {
        const val USER_AGENT = "ifed-aggregator"
        private val log = LoggerFactory.getLogger(AggregationProcess::class.java)
    }

    private val parser: Parser<AggregationRequest> = AggregationRequest.parser()
    private val channel = ctx.pubsubEndpoint?.let { GcpChannel(it) }
    private val requestStream = GcpReceiver(
        ctx.projectId,
        ctx.requestTopicId,
        USER_AGENT,
        parser,
        channel,
        ctx.concurrency
    )

    private val statusStream = GcpSender<AggregationStatus>(
        ctx.projectId,
        ctx.statusTopicId,
        USER_AGENT,
        channel
    )

    private val storage = createObjectStorage(ctx.storage)
    private val engines = EngineFactory(ctx.engine)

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
        val engine = engines.create(req.engine.type)
        val plan = storage.read(req.plan)
        val checkpoints = storage.read(req.checkpoints).map { it.content }// to channel
        val result = engine.aggregate(plan, checkpoints)
        aggregationStatus {
            requestId = req.requestId
            success = aggregationSuccess {
                checkpoint = storage.write(req.resultPath, result)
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