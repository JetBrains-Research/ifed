package org.jetbrains.ifed.aggregator.service

import org.jetbrains.ifed.aggregator.core.AggregationEngineContext
import org.slf4j.LoggerFactory

data class AggregatorContext(
    val temporalEndpoint: String,
    val port: Int = 0,
    val engine: AggregationEngineContext = AggregationEngineContext()
) {
    init {
        LoggerFactory.getLogger(AggregatorContext::class.java).info("Initializing...")
    }
}