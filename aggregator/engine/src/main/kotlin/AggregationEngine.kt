package org.jetbrains.ifed.aggregator.engine

import kotlinx.coroutines.channels.ReceiveChannel

interface AggregationEngine {
    suspend fun aggregate(plan: String, checkpoints: ReceiveChannel<String>): String
}