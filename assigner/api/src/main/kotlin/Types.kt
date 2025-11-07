package org.jetbrains.ifed.assigner.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType
import org.jetbrains.ifed.driver.api.Computation
import java.time.Duration

data class AgentSessionContext(
    val eligibleTasks: List<AgentTask> = emptyList(),
    val startToAssignTimeout: Duration = Duration.ofMinutes(1),
    val assignToSubmitTimeout: Duration = Duration.ofMinutes(1),
)

data class AgentAssignment(
    val taskIds: List<String> = emptyList(),
)

data class AgentSessionTaskSelector(
    val taskIds: List<String> = emptyList(),
)

data class AgentTask(
    val taskId: String = "",
    val iterationId: String = "",
    val computation: Computation = Computation(),
    val storage: ArtifactStorageType = ArtifactStorageType.InPlace,
)

data class AgentTasks(
    val tasks: List<AgentTask> = emptyList(),
)

data class IterationSubmission(
    val iterationId: String = "",
    val checkpoint: ArtifactReference = ArtifactReference(""),
)

data class AgentSessionResult(
    val submissions: List<IterationSubmission> = emptyList(),
)
