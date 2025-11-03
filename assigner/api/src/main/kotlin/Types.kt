package org.jetbrains.ifed.assigner.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import java.time.Duration

data class AgentSessionContext(
    val eligibleIterationIds: Set<String> = emptySet(),
    val startToAssignTimeout: Duration = Duration.ofMinutes(1),
    val assignToSubmitTimeout: Duration = Duration.ofMinutes(1),
)

data class AgentAssignment(
    val iterationIds: Set<String> = emptySet(),
)

data class IterationSubmission(
    val iterationId: String = "",
    val checkpoint: ArtifactReference = ArtifactReference(""),
)

data class AgentSessionResult(
    val submissions: List<IterationSubmission> = emptyList(),
)
