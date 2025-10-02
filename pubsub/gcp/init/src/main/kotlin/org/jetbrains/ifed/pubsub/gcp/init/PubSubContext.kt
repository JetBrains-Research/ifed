package org.jetbrains.ifed.pubsub.gcp.init

import com.google.api.gax.core.NoCredentialsProvider
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpChannel

data class PubSubContext(
    val channel: GcpChannel,
    val projectId: String,
    val credentialsProvider: NoCredentialsProvider = NoCredentialsProvider.create()
)