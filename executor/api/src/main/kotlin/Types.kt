package org.jetbrains.ifed.executor.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.std.NoArg
import org.jetbrains.ifed.engine.api.common.ComputationEngine

@NoArg
data class InitArgs(
  val taskId: String,
  val plan: ArtifactReference,
  val agentPlan: ArtifactReference,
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
  val agentStates: ArtifactGroupReference,
  val aggrState: String,
  val engine: ComputationEngine,
  val storage: ArtifactStorageSpec,
  val collectMetrics: Boolean = false,
)

@NoArg
data class AggregationResult(
  val aggrState: ArtifactReference,
  val metricsArtifact: ArtifactReference? = null,
)

@NoArg
data class PreparationResult(
  val agentState: ArtifactReference,
  val interState: ArtifactReference,
  val metricsArtifact: ArtifactReference? = null,
)

@NoArg
data class FinalizationArgs(
  val taskId: String,
  val storage: ArtifactStorageSpec,
  val engine: ComputationEngine,
  val plan: ArtifactReference,
  val aggrState: ArtifactReference,
  val interState: ArtifactReference,
  val serverState: String,
  val collectMetrics: Boolean = false,
)

@NoArg
data class FinalizationResult(
  val serverState: ArtifactReference,
  val metricsArtifact: ArtifactReference? = null,
)

@NoArg
data class PreparationArgs(
  val taskId: String,
  val storage: ArtifactStorageSpec,
  val engine: ComputationEngine,
  val plan: ArtifactReference,
  val serverState: ArtifactReference,
  val interState: String,
  val agentState: String,
  val collectMetrics: Boolean = false,
)

@NoArg
data class Catalog(
  val dependencies: Map<String, Map<String, String>>,
)
