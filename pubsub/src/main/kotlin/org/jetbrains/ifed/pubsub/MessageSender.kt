package org.jetbrains.ifed.pubsub

interface MessageSender<T> {
    suspend fun send(message: T)
}