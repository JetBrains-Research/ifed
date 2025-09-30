package org.jetbrains.org.jetbrains.ifed.pubsub.gcp

import com.google.api.gax.grpc.GrpcTransportChannel
import com.google.api.gax.rpc.FixedTransportChannelProvider
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder
import java.util.concurrent.TimeUnit

class GcpEmulatorChannel(val endpoint: String) : AutoCloseable {
    companion object {
        private val log = org.slf4j.LoggerFactory.getLogger(GcpEmulatorChannel::class.java)
    }

    private val channel: ManagedChannel = ManagedChannelBuilder.forTarget(endpoint).usePlaintext().build()

    fun createProvider() = FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel))
    override fun close() {
        try {
            channel.shutdown()
            val terminated = channel.awaitTermination(5, TimeUnit.SECONDS)
            if (!terminated!!) {
                log.warn("Channel did not terminate within timeout")
            }
        } catch (err: Throwable) {
            log.error("Error while closing channel", err)
        }
    }
}