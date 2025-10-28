package org.jetbrains.ifed.assigner

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import java.time.Duration

data class AgentSessionContext(
    val populationName: String,
    val iterationIds: Set<String>,
    val evalToAssignTimeout: Duration,
    val assignToSubmitTimeout: Duration,
)

data class AgentAssignment(
    val iterationIds: Set<String>,
)

data class IterationSubmission(
    val iterationId: String,
    val checkpoint: ArtifactReference,
)

data class AgentSessionResult(
    val submissions: List<IterationSubmission>,
)
