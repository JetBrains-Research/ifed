package org.jetbrains.ifed.executor.api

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
  val checkpoint: ArtifactReference = ArtifactReference(),
)

data class PreparationResult(
  val agentCheckpoint: ArtifactReference,
  val interCheckpoint: ArtifactReference
)

data class FinalizationArgs(
  val taskId: String = "",
  val storage: ArtifactStorageSpec = ArtifactStorageSpec.InPlace,
  val engine: ComputationEngine = ComputationEngine(),
  val plan: ArtifactReference = ArtifactReference(),
  val aggregatedCheckpoint: ArtifactReference,
  val interCheckpoint: ArtifactReference,
  val serverCheckpoint: String,
)

data class FinalizationResult(
  val checkpoint: ArtifactReference,
)

data class AgentPlanArgs(
  val taskId: String = "",
  val iterationNumber: Long? = null,
  val plan: ArtifactReference = ArtifactReference(),
  val storage: ArtifactStorageSpec = ArtifactStorageSpec.InPlace,
  val clientPlan: String = "",
  val engine: ComputationEngine = ComputationEngine(),
)

data class AgentPlanResult(
  val plan: ArtifactReference = ArtifactReference(),
)

data class PreparationArgs(
  val taskId: String = "",
  val storage: ArtifactStorageSpec = ArtifactStorageSpec.InPlace,
  val engine: ComputationEngine = ComputationEngine(),
  val plan: ArtifactReference = ArtifactReference(),
  val serverCheckpoint: ArtifactReference = ArtifactReference(),
  val interCheckpoint: String = "",
  val clientCheckpoint: String = "",
)
