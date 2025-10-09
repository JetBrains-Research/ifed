package org.jetbrains.ifed.aggregator.service

import org.jetbrains.ifed.objectStorage.factory.StorageContext

data class AggregationContext(
    val projectId: String,
    val requestTopicId: String,
    val statusTopicId: String,
    val userAgent: String,
    val port: Int,
    val pubsubEndpoint: String?,
    val concurrency: Int = 1,
    val storage: StorageContext,
    val engine: EngineContext = EngineContext(),
) {
    companion object
}