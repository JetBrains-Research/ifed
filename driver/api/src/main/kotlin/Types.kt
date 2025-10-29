package org.jetbrains.ifed.driver.api

import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.engine.api.ComputationEngine
import java.time.Duration

data class Range(
    val min: Int = 0,
    val max: Int = 0,
)

data class Population(
    val name: String = "",
    val cardinality: Range = Range(),
)

data class Computation(
    val engine: ComputationEngine = ComputationEngine(),
    val plan: ArtifactReference = ArtifactReference(),
    val sourceCheckpoint: ArtifactReference = ArtifactReference(),
    val targetCheckpoint: ArtifactReference = ArtifactReference(),
    val workDir: String = "",
    val startToAssignTimeout: Duration = Duration.ofMinutes(1),
    val assignToSubmitTimeout: Duration = Duration.ofMinutes(1),
    val aggregateTimeout: Duration = Duration.ofMinutes(1),
)

data class FederatedTask(
    val population: Population = Population(),
    val computation: Computation = Computation(),
    val storage: ArtifactStorageSpec = ArtifactStorageSpec.InPlace,
    val iterationCount: Int = 0,
)

data class FederatedTaskResult(
    val targetCheckpoint: ArtifactReference = ArtifactReference(),
)

data class FederatedIteration(
    val taskId: String = "",
    val iterationNumber: Int = 0,
    val population: Population = Population(),
    val computation: Computation = Computation(),
    val storage: ArtifactStorageSpec = ArtifactStorageSpec.InPlace,
)

data class AssignedAgent(
    val agentId: String = "",
)

data class IterationAssignment(
    val engine: ComputationEngine = ComputationEngine(),
    val plan: ArtifactReference = ArtifactReference(),

    val storage: ArtifactStorageSpec = ArtifactStorageSpec.InPlace,
    val baseDir: String = "",
    val sourceCheckpoint: ArtifactReference = ArtifactReference(),
    val targetCheckpoint: ArtifactReference = ArtifactReference(),
)

data class FederatedIterationResult(
    val targetCheckpoint: ArtifactReference = ArtifactReference(),
)

data class FederatedIterationQuery(
    val populationName: String = "",
)

data class FederatedIterationQueryResult(
    val iterationIds: List<String> = emptyList(),
)

data class AgentIterationAssignment(
    val agentId: String = "",
)

data class AgentIterationSubmission(
    val agentId: String = "",
    val checkpoint: ArtifactReference = ArtifactReference(),
)