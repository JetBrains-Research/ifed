package org.jetbrains.ifed.aggregator

import org.jetbrains.ifed.objectStorage.ObjectStorageType

data class AggregationContext(
    val projectId: String,
    val requestSubId: String,
    val statusTopicId: String,
    val userAgent: String,
    val port: Int,
    val pubsubEndpoint: String?,
    val concurrency: Int = 1,
    val storageType: ObjectStorageType,
) {
    companion object
}