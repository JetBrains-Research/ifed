package org.jetbrains.ifed.aggregator

import kotlinx.coroutines.flow.Flow

interface MessageReceiver<T> : AutoCloseable {
    suspend fun flow() : Flow<Inbound<T>>
}