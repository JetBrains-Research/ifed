package org.jetbrains.ifed.aggregator.api

import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.objectStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.objectStorage.api.ArtifactReference
import org.jetbrains.ifed.objectStorage.api.ArtifactStorageSpec

data class AggregationTask(
    val plan: ArtifactReference,
    val sourceCheckpoints: ArtifactGroupReference,
    val targetCheckpoint: ArtifactReference,
    val engine: ComputationEngine,
    val storage: ArtifactStorageSpec,
)

data class AggregationResult(
    val targetCheckpoint: ArtifactReference,
)