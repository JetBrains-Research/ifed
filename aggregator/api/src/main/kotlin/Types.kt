package org.jetbrains.ifed.aggregator.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine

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