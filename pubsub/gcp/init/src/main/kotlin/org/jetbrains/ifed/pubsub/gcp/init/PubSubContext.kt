package org.jetbrains.ifed.pubsub.gcp.init

import com.google.api.gax.core.NoCredentialsProvider
import org.jetbrains.org.jetbrains.ifed.pubsub.gcp.GcpEmulatorChannel

class PubSubContext(val emulatorChannel: GcpEmulatorChannel, val projectId: String) {
    val credentialsProvider: NoCredentialsProvider = NoCredentialsProvider.create()
}