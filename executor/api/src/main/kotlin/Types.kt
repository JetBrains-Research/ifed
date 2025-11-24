package org.jetbrains.ifed.executor.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactGroupReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine

data class AggregationArgs(
  val taskId: String,
  val iterationNumber: Long,
  val plan: ArtifactReference,
  val sourceCheckpoints: ArtifactGroupReference,
  val targetCheckpoint: String,
  val engine: ComputationEngine,
  val storage: ArtifactStorageSpec,
) {
  constructor() : this(
    taskId = "",
    iterationNumber = 0,
    plan = ArtifactReference(),
    sourceCheckpoints = ArtifactGroupReference(),
    targetCheckpoint = "",
    engine = ComputationEngine(),
    storage = ArtifactStorageSpec.Unknown,
  )
}

data class AggregationResult(
  val checkpoint: ArtifactReference,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    checkpoint = ArtifactReference(),
  )
}

data class PreparationResult(
  val agentCheckpoint: ArtifactReference,
  val interCheckpoint: ArtifactReference
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    agentCheckpoint = ArtifactReference(),
    interCheckpoint = ArtifactReference(),
  )
}

data class FinalizationArgs(
  val taskId: String,
  val storage: ArtifactStorageSpec,
  val engine: ComputationEngine,
  val plan: ArtifactReference,
  val aggregatedCheckpoint: ArtifactReference,
  val interCheckpoint: ArtifactReference,
  val serverCheckpoint: String,
) {
  constructor() : this(
    taskId = "",
    storage = ArtifactStorageSpec.Unknown,
    engine = ComputationEngine(),
    plan = ArtifactReference(),
    aggregatedCheckpoint = ArtifactReference(),
    interCheckpoint = ArtifactReference(),
    serverCheckpoint = "",
  )
}

data class FinalizationResult(
  val checkpoint: ArtifactReference,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    checkpoint = ArtifactReference(),
  )
}

data class AgentPlanArgs(
  val taskId: String,
  val iterationNumber: Long?,
  val plan: ArtifactReference,
  val storage: ArtifactStorageSpec,
  val clientPlan: String,
  val engine: ComputationEngine,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    taskId = "",
    iterationNumber = null,
    plan = ArtifactReference(),
    storage = ArtifactStorageSpec.Unknown,
    clientPlan = "",
    engine = ComputationEngine(),
  )
}

data class AgentPlanResult(
  val plan: ArtifactReference,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(
    plan = ArtifactReference(),
  )
}

data class PreparationArgs(
  val taskId: String,
  val storage: ArtifactStorageSpec,
  val engine: ComputationEngine,
  val plan: ArtifactReference,
  val serverCheckpoint: ArtifactReference,
  val interCheckpoint: String,
  val agentCheckpoint: String,
) {
  constructor() : this(
    taskId = "",
    storage = ArtifactStorageSpec.Unknown,
    engine = ComputationEngine(),
    plan = ArtifactReference(),
    serverCheckpoint = ArtifactReference(),
    interCheckpoint = "",
    agentCheckpoint = "",
  )
}
