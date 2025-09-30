package org.jetbrains.ifed.pubsub.gcp.init

import com.google.api.gax.core.NoCredentialsProvider
import com.google.api.gax.grpc.GrpcTransportChannel
import com.google.api.gax.rpc.FixedTransportChannelProvider
import io.grpc.ManagedChannel
import io.grpc.ManagedChannelBuilder

class PubSubContext(emulatorHost: String, val projectId: String) {
    val channel: ManagedChannel = ManagedChannelBuilder.forTarget(emulatorHost)
        .usePlaintext()
        .build()

    val channelProvider: FixedTransportChannelProvider = FixedTransportChannelProvider.create(GrpcTransportChannel.create(channel))
    val credentialsProvider: NoCredentialsProvider = NoCredentialsProvider.create()
}