package org.jetbrains.ifed.executor.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.ComputationEngine

@NoArg
data class InitArgs(
  val taskId: String,
  val plan: ArtifactReference,
  val serverState: String,
  val engine: ComputationEngine,
  val storage: ArtifactStorageSpec,
)

@NoArg
data class InitResult(
  val serverState: ArtifactReference,
)

@NoArg
data class AggregationArgs(
  val taskId: String,
  val iterationNumber: Long,
  val plan: ArtifactReference,
  val sourceCheckpoints: ArtifactGroupReference,
  val targetCheckpoint: String,
  val engine: ComputationEngine,
  val storage: ArtifactStorageSpec,
)

@NoArg
data class AggregationResult(
  val checkpoint: ArtifactReference,
)

@NoArg
data class PreparationResult(
  val agentCheckpoint: ArtifactReference,
  val interCheckpoint: ArtifactReference
)

@NoArg
data class FinalizationArgs(
  val taskId: String,
  val storage: ArtifactStorageSpec,
  val engine: ComputationEngine,
  val plan: ArtifactReference,
  val aggregatedCheckpoint: ArtifactReference,
  val interCheckpoint: ArtifactReference,
  val serverCheckpoint: String,
)

@NoArg
data class FinalizationResult(
  val checkpoint: ArtifactReference,
)

@NoArg
data class AgentPlanArgs(
  val taskId: String,
  val iterationNumber: Long?,
  val plan: ArtifactReference,
  val storage: ArtifactStorageSpec,
  val clientPlan: String,
  val engine: ComputationEngine,
)

@NoArg
data class AgentPlanResult(
  val plan: ArtifactReference,
)

@NoArg
data class PreparationArgs(
  val taskId: String,
  val storage: ArtifactStorageSpec,
  val engine: ComputationEngine,
  val plan: ArtifactReference,
  val serverCheckpoint: ArtifactReference,
  val interCheckpoint: String,
  val agentCheckpoint: String,
)
