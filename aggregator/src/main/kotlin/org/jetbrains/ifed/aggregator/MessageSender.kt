package org.jetbrains.ifed.aggregator

interface MessageSender<T> {
    suspend fun send(message: T)
}