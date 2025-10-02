package org.jetbrains.ifed.aggregator.engine.json

import kotlinx.coroutines.flow.Flow
import org.jetbrains.ifed.aggregator.engine.AggregationEngine

class JsonAggregationEngine : AggregationEngine {
    override suspend fun aggregate(plan: String, checkpoints: Flow<String>): String {
        return "test-checkpoint-json"
    }
}