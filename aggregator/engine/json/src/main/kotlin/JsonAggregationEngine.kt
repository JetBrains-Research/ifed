package org.jetbrains.ifed.aggregator.engine.json

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.toList
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.ifed.aggregator.engine.AggregationEngine
import org.jetbrains.ifed.common.map

@Serializable
private data class Plan(
    val agg: String
)

class JsonAggregationEngine : AggregationEngine {
    override suspend fun aggregate(plan: String, checkpoints: ReceiveChannel<String>): String {
        val agg = Json.decodeFromString<Plan>(plan).agg
        if (agg == "sum") {
            val cps = checkpoints.map { it.toInt() }.toList()
            return cps.sum().toString()
        }

        throw IllegalArgumentException("Only sum aggregation is supported, but got '$agg'")
    }
}