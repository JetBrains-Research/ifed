package org.jetbrains.ifed.aggregator.engine

import kotlinx.coroutines.flow.Flow

interface AggregationEngine {
    suspend fun aggregate(plan: String, checkpoints: Flow<String>): String
}