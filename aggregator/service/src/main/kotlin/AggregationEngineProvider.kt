package org.jetbrains.ifed.aggregator.service

import org.jetbrains.ifed.aggregator.api.proto.AggregationEngine
import org.jetbrains.ifed.aggregator.engine.json.JsonAggregationEngine
import org.jetbrains.ifed.aggregator.engine.tff.TffAggregationEngine

data class EngineContext(
    val batchSize: Int = 1,
)

class AggregationEngineProvider(ctx: EngineContext) {
    private val jsonEngine = JsonAggregationEngine()
    private val tffEngine = TffAggregationEngine(ctx.batchSize)

    fun provide(type: AggregationEngine.Type) = when (type) {
        AggregationEngine.Type.JSON -> jsonEngine
        AggregationEngine.Type.TFF -> tffEngine
        else -> throw IllegalArgumentException("Unknown aggregation engine type: $type")
    }
}