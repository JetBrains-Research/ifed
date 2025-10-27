package org.jetbrains.ifed.driver.api

import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.objectStorage.api.ArtefactReference
import org.jetbrains.ifed.objectStorage.api.ArtefactStorage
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
    val plan: ArtefactReference,
    val sourceCheckpoint: ArtefactReference,
    val targetCheckpoint: ArtefactReference,
    val tempDir: String,
    val assignToSubmitTimeout: Duration,
    val startToAssignTimeout: Duration,
    val aggregateTimeout: Duration,
)

data class FederatedTask(
    val population: Population,
    val computation: Computation,
    val storage: ArtefactStorage,
    val iterationCount: Int,
)

data class FederatedTaskResult(
    val targetCheckpoint: ArtefactReference,
)

data class FederatedIteration(
    val taskId: String,
    val iterationNumber: Int,
    val population: Population,
    val computation: Computation,
    val storage: ArtefactStorage,
)

data class RemoteAgent(
    val agentId: String
)

data class FederatedIterationAssignment(
    val engine: ComputationEngine,
    val plan: ArtefactReference,

    val storage: ArtefactStorage,
    val baseDir: String,
    val sourceCheckpoint: ArtefactReference,
    val targetCheckpoint: ArtefactReference,
)

data class FederatedIterationResult(
    val targetCheckpoint: ArtefactReference,
)

data class FederatedIterationQuery(
    val populationName: String,
)

data class FederatedIterationQueryResult(
    val iterationIds: List<String>,
)

data class RemoteAgentAssignment(
    val agentId: String,
)

data class RemoteAgentSubmission(
    val agentId: String,
    val checkpoint: ArtefactReference,
)