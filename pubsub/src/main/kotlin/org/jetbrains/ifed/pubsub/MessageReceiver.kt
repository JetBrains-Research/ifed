package org.jetbrains.ifed.pubsub

import kotlinx.coroutines.flow.Flow

interface MessageReceiver<T> : AutoCloseable {
    suspend fun flow() : Flow<Inbound<T>>
}