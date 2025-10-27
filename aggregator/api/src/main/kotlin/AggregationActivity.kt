package org.jetbrains.ifed.aggregator.api

import io.temporal.activity.ActivityInterface
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.objectStorage.api.ArtefactGroupReference
import org.jetbrains.ifed.objectStorage.api.ArtefactReference

data class AggregationTask(
    val plan: ArtefactReference,
    val sourceCheckpoints: ArtefactGroupReference,
    val targetCheckpoint: ArtefactReference,
    val engine: ComputationEngine,
)

data class AggregationResult(
    val targetCheckpoint: ArtefactReference,
)

@ActivityInterface
interface AggregationActivity {
    fun aggregate(task: AggregationTask): AggregationResult
}