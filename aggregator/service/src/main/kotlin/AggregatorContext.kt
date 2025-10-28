package org.jetbrains.ifed.aggregator.service

import org.jetbrains.ifed.aggregator.core.AggregationEngineContext

data class AggregatorContext(
    val temporalEndpoint: String,
    val port: Int,
    val engine: AggregationEngineContext
) {
    companion object
}