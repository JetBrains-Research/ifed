package org.jetbrains.ifed.driver.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import java.time.Duration

data class Range(
    val min: Int,
    val max: Int,
)

data class Population(
    val name: String,
    val cardinality: Range,
)

data class Computation(
    val engine: ComputationEngine,
    val plan: ArtifactReference,
    val sourceCheckpoint: ArtifactReference,
    val targetCheckpoint: ArtifactReference,
    val tempDir: String,
    val assignToSubmitTimeout: Duration,
    val startToAssignTimeout: Duration,
    val aggregateTimeout: Duration,
)

data class FederatedTask(
    val population: Population,
    val computation: Computation,
    val storage: ArtifactStorageSpec,
    val iterationCount: Int,
)

data class FederatedTaskResult(
    val targetCheckpoint: ArtifactReference,
)

data class FederatedIteration(
    val taskId: String,
    val iterationNumber: Int,
    val population: Population,
    val computation: Computation,
    val storage: ArtifactStorageSpec,
)

data class AssignedAgent(
    val agentId: String
)

data class IterationAssignment(
    val engine: ComputationEngine,
    val plan: ArtifactReference,

    val storage: ArtifactStorageSpec,
    val baseDir: String,
    val sourceCheckpoint: ArtifactReference,
    val targetCheckpoint: ArtifactReference,
)

data class FederatedIterationResult(
    val targetCheckpoint: ArtifactReference,
)

data class FederatedIterationQuery(
    val populationName: String,
)

data class FederatedIterationQueryResult(
    val iterationIds: List<String>,
)

data class AgentIterationAssignment(
    val agentId: String,
)

data class AgentIterationSubmission(
    val agentId: String,
    val checkpoint: ArtifactReference,
)