package org.jetbrains.ifed.aggregator

data class Inbound<T>(
    val msg: T,
    val ack: () -> Unit,
    val nack: () -> Unit
)