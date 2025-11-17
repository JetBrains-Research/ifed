package org.jetbrains.ifed.aggregator.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine

data class AggregationArgs(
  val taskId: String = "",
  val iterationNumber: Long = 0,
  val plan: ArtifactReference = ArtifactReference(),
  val sourceCheckpoints: ArtifactGroupReference = ArtifactGroupReference(""),
  val targetCheckpoint: String = "",
  val engine: ComputationEngine = ComputationEngine(),
  val storage: ArtifactStorageSpec = ArtifactStorageSpec.InPlace,
)

data class AggregationResult(
  val targetCheckpoint: ArtifactReference = ArtifactReference(),
)

data class ClientPlanArgs(
  val taskId: String = "",
  val iterationNumber: Long? = null,
  val plan: ArtifactReference = ArtifactReference(),
  val storage: ArtifactStorageSpec = ArtifactStorageSpec.InPlace,
  val clientPlan: String = "",
  val engine: ComputationEngine = ComputationEngine(),
)

data class ClientPlanResult(
  val clientPlan: ArtifactReference = ArtifactReference(),
)
