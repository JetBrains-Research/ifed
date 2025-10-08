package org.jetbrains.ifed.aggregator.engine.json

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.channels.toList
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.ifed.aggregator.engine.api.AggregationEngine
import org.jetbrains.ifed.common.map


@Serializable
private data class Plan(
    val agg: String
)

class JsonAggregationEngine : AggregationEngine {
    override suspend fun aggregate(plan: ByteString, checkpoints: ReceiveChannel<ByteString>): ByteString {
        val agg = Json.decodeFromString<Plan>(plan.decodeToString()).agg
        return if (agg == "sum") {
            checkpoints
                .map { it.decodeToString().toInt() }
                .toList()
                .sum()
                .toString()
                .encodeToByteString()
        } else {
            throw IllegalArgumentException("Only sum aggregation is supported, but got '$agg'")
        }
    }
}