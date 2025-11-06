package org.jetbrains.ifed.aggregator.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageRoot
import org.jetbrains.ifed.engine.api.ComputationEngine

data class AggregationTask(
    val federatedTaskId: String = "",
    val federatedIterationNumber: Long = 0,
    val plan: ArtifactReference = ArtifactReference(),
    val sourceCheckpoints: ArtifactGroupReference = ArtifactGroupReference(""),
    val targetCheckpoint: ArtifactReference = ArtifactReference(),
    val engine: ComputationEngine = ComputationEngine(),
    val storage: ArtifactStorageRoot = ArtifactStorageRoot.InPlace,
)

data class AggregationResult(
    val targetCheckpoint: ArtifactReference = ArtifactReference(),
)