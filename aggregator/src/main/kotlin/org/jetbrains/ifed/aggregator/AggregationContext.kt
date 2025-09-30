package org.jetbrains.ifed.aggregator

data class AggregationContext(
    val projectId: String,
    val requestSubscriptionId: String,
    val statusTopicId: String,
    val userAgent: String,
    val port: Int,
    val emulatorHost: String?,
) {
    companion object
}