package org.jetbrains.ifed.aggregator.api

import io.temporal.activity.ActivityInterface

@ActivityInterface
interface AggregationActivity {
    fun aggregate(task: AggregationTask): AggregationResult
}