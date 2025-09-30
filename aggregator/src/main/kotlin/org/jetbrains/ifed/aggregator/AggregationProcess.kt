package org.jetbrains.ifed.aggregator

import com.google.protobuf.Parser
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.withContext
import org.jetbrains.aggregator.api.AggregationNotification
import org.jetbrains.aggregator.api.AggregationRequest
import org.jetbrains.aggregator.api.AggregationSuccess
import org.jetbrains.ifed.pubsub.MessageReceiver
import org.jetbrains.ifed.pubsub.MessageSender
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpReceiver
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpSender
import org.slf4j.LoggerFactory

class AggregationProcess(
    private val requestStream: MessageReceiver<AggregationRequest>,
    private val statusStream: MessageSender<AggregationNotification>,
) : AutoCloseable {
    companion object {
        private val log = LoggerFactory.getLogger(AggregationProcess::class.java)
    }

    constructor(ctx: AggregationContext) : this(
        GcpReceiver(ctx.projectId, ctx.requestSubscriptionId, ctx.userAgent, AggregationRequest.parser()),
        GcpSender(ctx.projectId, ctx.statusTopicId, ctx.userAgent)
    )

    suspend fun run() = requestStream.flow()
            .buffer()
            .collect { req -> withContext(NonCancellable) {
                log.info("[Aggregator] Received request: {}", req.msg.requestId)
                try {
                    // todo: logic
                    req.ack()
                } catch (t: Throwable) {
                    log.error("Failed to org.jetbrains.ifed.aggregator.process request {}", req.msg.requestId, t)
                    req.nack()
                    return@withContext
                }

                val notification = AggregationNotification.newBuilder()
                    .setRequestId(req.msg.requestId)
                    .setSuccess(AggregationSuccess.newBuilder().build())
                    .build()
                try {
                    statusStream.send(notification)
                } catch (t: Throwable) {
                    log.error("Failed to send notification for request={}", req.msg.requestId, t)
                }
            } }

    override fun close() {
        try {
            requestStream.close()
        } catch (_: Exception) {}
        // MessageSender is not AutoCloseable; nothing to close
    }
}