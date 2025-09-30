package org.jetbrains.ifed.aggregator

import com.google.protobuf.Parser
import com.google.pubsub.v1.SubscriptionName
import com.google.pubsub.v1.TopicName
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withContext
import org.jetbrains.aggregator.api.AggregationRequest
import org.jetbrains.aggregator.api.AggregationStatus
import org.jetbrains.aggregator.api.AggregationSuccess
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpEmulatorChannel
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.slf4j.LoggerFactory

class AggregationProcess(ctx: AggregationContext) : AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(AggregationProcess::class.java)
    }

    private val statusTopicName = TopicName.of(ctx.projectId, ctx.statusTopicId)
    private val requestSubscriptionName = SubscriptionName.of(ctx.projectId, ctx.requestSubscriptionId)
    private val parser: Parser<AggregationRequest> = AggregationRequest.parser()
    private val emulatorChannel = ctx.emulatorHost?.let { GcpEmulatorChannel(it) }
    private val requestStream = GcpReceiver(requestSubscriptionName, ctx.userAgent, parser, emulatorChannel)
    private val statusStream = GcpSender<AggregationStatus>(statusTopicName, ctx.userAgent, emulatorChannel)

    suspend fun run() = requestStream.flow()
        .buffer()
        .collect { req ->
            withContext(NonCancellable) {
                log.info("[Aggregator] Received request: {}", req.msg.requestId)
                try {
                    // todo: logic
                    req.ack()
                } catch (t: Throwable) {
                    log.error("Failed to org.jetbrains.ifed.aggregator.process request {}", req.msg.requestId, t)
                    req.nack()
                    return@withContext
                }

                val status = AggregationStatus.newBuilder()
                    .setRequestId(req.msg.requestId)
                    .setSuccess(AggregationSuccess.newBuilder().build())
                    .build()
                try {
                    statusStream.send(status)
                } catch (t: Throwable) {
                    log.error("Failed to send notification for request={}", req.msg.requestId, t)
                }
            }
        }

    override fun close() {
        requestStream.close()
        statusStream.close()
        emulatorChannel?.close()
    }
}