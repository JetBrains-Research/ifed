package org.jetbrains.ifed.aggregator

import com.google.protobuf.Parser
import com.google.pubsub.v1.SubscriptionName
import com.google.pubsub.v1.TopicName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withContext
import org.jetbrains.aggregator.api.*
import org.jetbrains.ifed.aggregator.engine.json.JsonAggregationEngine
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpChannel
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpSender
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

    private val engines = arrayOf(
        JsonAggregationEngine() // AggregationEngine.Type.JSON = 0
    )

    suspend fun run() = requestStream.flow()
        .buffer()
        .collect { req ->
            withContext(NonCancellable) {
                // todo: get better
                log.debug("[Aggregator] Received request: {}", req.msg.requestId)
                val status = try {
                    val engine = engines.getOrNull(req.msg.engine.type.number)
                    if (engine == null) {
                        aggregationStatus {
                            requestId = req.msg.requestId
                            error = aggregationError {
                                reason = "Unknown engine type: ${req.msg.engine.type}"
                            }
                        }
                    } else {
                        val result = engine.aggregate(
                            req.msg.plan.target,
                            req.msg.checkpoints.targetsList.asFlow()
                        )

                        aggregationStatus {
                            requestId = req.msg.requestId
                            success = aggregationSuccess {
                                aggregatedCheckpoint = location {
                                    root = locationRoot { inplace = LocationRoot.InPlace.getDefaultInstance() }
                                    target = result
                                }
                            }
                        }
                    }

                    // todo: write a logic by handling different types of locations
                } catch (t: Throwable) {
                    log.error("Failed to process request {}", req.msg.requestId, t)
                    req.nack()
                    return@withContext
                }

                log.debug("[Aggregator] Sending response: {}", status)
                try {
                    statusStream.send(status)
                    req.ack()
                } catch (t: Throwable) {
                    log.error("Failed to send notification for request={}", req.msg.requestId, t)
                    req.nack()
                }
            }
        }

    override fun close() {
        requestStream.close()
        statusStream.close()
        channel?.close()
    }
}