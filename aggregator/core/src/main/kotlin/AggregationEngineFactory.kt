package org.jetbrains.ifed.aggregator.core

import org.jetbrains.ifed.aggregator.engine.tff.TffAggregationEngine
import org.jetbrains.ifed.engine.api.ComputationEngineType
import org.jetbrains.ifed.engine.json.JsonAggregationEngine

data class AggregationEngineContext(
    val batchSize: Int = 1,
)

class AggregationEngineFactory(ctx: AggregationEngineContext) {
    private val jsonEngine = JsonAggregationEngine()
    private val tffEngine = TffAggregationEngine(ctx.batchSize)

    fun create(type: ComputationEngineType) = when (type) {
        ComputationEngineType.JSON -> jsonEngine
        ComputationEngineType.TFF -> tffEngine
    }
}