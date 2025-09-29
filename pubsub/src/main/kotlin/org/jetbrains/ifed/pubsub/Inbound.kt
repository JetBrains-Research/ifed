package org.jetbrains.ifed.pubsub

data class Inbound<T>(
    val msg: T,
    val ack: () -> Unit,
    val nack: () -> Unit
)