package org.jetbrains.ifed.assigner

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import java.time.Duration

data class AgentSessionContext(
    val populationName: String = "",
    val iterationIds: Set<String> = emptySet(),
    val evalToAssignTimeout: Duration = Duration.ofMinutes(1),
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
