package org.jetbrains.ifed.aggregator

import org.jetbrains.ifed.aggregator.api.AggregationEngine
import org.jetbrains.ifed.aggregator.engine.json.JsonAggregationEngine

class AggregationEngineProvider {
    private val jsonEngine = JsonAggregationEngine()

    fun provide(type: AggregationEngine.Type) = when (type) {
        AggregationEngine.Type.JSON -> jsonEngine
        else -> throw IllegalArgumentException("Unknown aggregation engine type: $type")
    }
}