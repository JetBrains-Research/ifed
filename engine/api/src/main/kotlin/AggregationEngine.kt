package org.jetbrains.ifed.engine.api

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.io.bytestring.ByteString

interface AggregationEngine {
    suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString
}