package org.jetbrains.ifed.assigner.api.http

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.driver.api.http.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.Population
import org.jetbrains.ifed.engine.api.ComputationEngine
import java.time.Duration

data class AgentTask(
  val agentId: String,          // note: deprecated in ProtocolV2
  val taskId: String,
  val iterationId: String,
  val iterationNumber: Long,
  val population: Population,
  val engine: ComputationEngine,
  val policy: ComputationPolicy,
  val plan: ArtifactReference,
  val sourceCheckpoint: ArtifactReference,
  val targetCheckpoint: String, // note: deprecated in ProtocolV2
  val storage: ArtifactStorageSpec,
) {
  constructor() : this(
    "", "", "", 0, Population(), ComputationEngine(), ComputationPolicy(),
    ArtifactReference(), ArtifactReference(), "", ArtifactStorageSpec.Unknown
  )
}

data class AgentSessionContext(
  val eligibleTasks: List<AgentTask>,
  val startToAssignTimeout: Duration,
  val assignToSubmitTimeout: Duration,
) {
  constructor() : this(
    eligibleTasks = emptyList(),
    startToAssignTimeout = Duration.ofMinutes(1),
    assignToSubmitTimeout = Duration.ofMinutes(1),
  )
}

data class AgentAssignment(
  val taskIds: List<String>,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(taskIds = emptyList())
}

data class AgentSessionTaskSelector(
  val taskIds: List<String>,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(taskIds = emptyList())
}

data class AgentTasks(
  val tasks: List<AgentTask>,
) {
  @Suppress("UNUSED_PARAMETER") // for Temporal serialization
  constructor() : this(tasks = emptyList())
}

data class TaskSubmission(
  val taskId: String,
) {
  constructor() : this(taskId = "")
}

data class AgentSessionResult(
  val submissions: List<TaskSubmission>,
) {
  constructor() : this(submissions = emptyList())
}
