package org.jetbrains.ifed.assigner.core

import com.google.protobuf.duration
import com.google.protobuf.kotlin.toByteString
import io.temporal.api.common.v1.WorkflowExecution
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType
import org.jetbrains.ifed.assigner.api.*
import org.jetbrains.ifed.assigner.api.Constants.Companion.ASSIGNMENT_TASK_QUEUE
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpec.TaskInfo.TaskAssignmentMode
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpecKt.taskInfo
import org.jetbrains.ifed.assigner.api.proto.ResourceKt.inlineResource
import org.jetbrains.ifed.assigner.api.proto.TaskAssignmentKt.aggregationInfo
import org.jetbrains.ifed.driver.api.Constants.Companion.SA_ASSIGNABLE
import org.jetbrains.ifed.driver.api.Constants.Companion.SA_POPULATION
import org.jetbrains.ifed.driver.api.FederatedIteration
import org.jetbrains.ifed.driver.api.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.Version
import org.slf4j.LoggerFactory.getLogger
import java.time.Duration

data class FederatedProtocolContext(
    val gatewayEndpoint: String = "",
    val startToAssignTimeout: Duration = Duration.ofMinutes(1),
    val assignToSubmitTimeout: Duration = Duration.ofMinutes(10), // todo: make better, it depends of the task size

    val eligibilityAcceptDelayMin: Duration = Duration.ofSeconds(0),
    val eligibilityAcceptDelayMax: Duration = Duration.ofSeconds(0),
    val eligibilityRejectDelayMin: Duration = Duration.ofSeconds(0),
    val eligibilityRejectDelayMax: Duration = Duration.ofSeconds(0),
)

class FederatedProtocol(
    private val ctx: FederatedProtocolContext,
    private val client: WorkflowClient
) {
    companion object {
        private val log = getLogger(FederatedProtocol::class.java)
    }

    suspend fun requestEligibleTasks(request: EligibilityEvalTaskRequest): EligibilityEvalTaskResponse {
        val populations = expandPopulation(request.populationName)
        if (populations.isEmpty()) {
            log.debug("No population set")
            return reject(RejectionReason.Enum.UNRECOGNIZED)
        }

        val query = makeQuery(populations)
        val agentVersion = Version.parse(request.clientVersion.versionCode)
        val iterations = searchActiveIterations(query, agentVersion, request.populationName)
        if (iterations.isEmpty()) {
            log.debug("No tasks found for {}", request.populationName)
            return reject(RejectionReason.Enum.NO_TASK_AVAILABLE)
        }

        // todo: protect from DDoS
        val session = startAgentSessionWorkflow(iterations)
        return eligibilityEvalTaskResponse {
            sessionId = session.workflowId
            retryWindowIfAccepted = retryWindow {
                delayMin = duration { seconds = ctx.eligibilityAcceptDelayMin.seconds }
                delayMax = duration { seconds = ctx.eligibilityAcceptDelayMax.seconds }
            }
            taskAssignmentForwardingInfo = forwardingInfo {
                targetUriPrefix = ctx.gatewayEndpoint
            }
            eligibilityEvalTask = eligibilityEvalTask {
                populationEligibilitySpec = resource {
                    inlineResource = inlineResource {
                        data = makeEligibilitySpec(iterations).toByteString()
                    }
                }
            }
        }
    }

    suspend fun assignTasks(request: PerformMultipleTaskAssignmentsRequest): PerformMultipleTaskAssignmentsResponse {
        val session = client.newWorkflowStub(
            AgentSessionWorkflow::class.java,
            request.sessionId
        )

        session.assign(AgentAssignment(request.taskNamesList))
        val sessionTasks = withContext(Dispatchers.IO) {
            session.getTasks(AgentSessionTaskSelector(request.taskNamesList))
        }

        return performMultipleTaskAssignmentsResponse {
            sessionTasks.tasks.forEach { task ->
                taskAssignments.add(
                    taskAssignment {
                        aggregationDataForwardingInfo = forwardingInfo { targetUriPrefix = ctx.gatewayEndpoint }
                        // @note: for client diffP use another one, get from a task
                        aggregationInfo = aggregationInfo {}
                        sessionId = request.sessionId
                        aggregationId = request.sessionId
                        // todo: generate short-lived JWT token for current session + task + iteration
                        authorizationToken = task.taskId
                        taskName = task.taskId
                        plan = toSource(task.computation.plan, task.storage)
                        initCheckpoint = toSource(task.computation.sourceCheckpoint, task.storage)
                    }
                )
            }
        }
    }

    suspend fun startDataUpload(request: StartAggregationDataUploadRequest): StartAggregationDataUploadResponse {
        val sessionId = request.aggregationId
        // todo: make authorizationToken as JWT, here: validate & extract taskId from it
        val taskId = request.authorizationToken
        val session = client.newWorkflowStub(AgentSessionWorkflow::class.java, sessionId)
        val task = withContext(Dispatchers.IO) {
            session.getTasks(AgentSessionTaskSelector(listOf(taskId))).tasks.let {
                it.singleOrNull() ?: throw IllegalArgumentException("No task found for $taskId in $sessionId")
            }
        }

        val localCheckpointRef = ArtifactReference("${task.computation.workDir}/${sessionId}/checkpoint")
        return startAggregationDataUploadResponse {
            aggregationProtocolForwardingInfo = forwardingInfo { targetUriPrefix = ctx.gatewayEndpoint }
            // todo: generate signed url
            resource = toTarget(localCheckpointRef, task.storage)
            // todo: generate short-lived JWT token for current taskId
            clientToken = taskId
        }
    }

    fun submitTaskResult(request: SubmitAggregationResultRequest) {
        val sessionId = request.aggregationId
        // todo: make clientToken as JWT, here: validate & extract taskId from it
        val taskId = request.clientToken
        val session = client.newWorkflowStub(AgentSessionWorkflow::class.java, sessionId)
        val checkpointRef = ArtifactReference(request.resourceName)
        session.submit(TaskSubmission(taskId = taskId, targetCheckpoint = checkpointRef))
    }

    fun abortTask(request: AbortAggregationRequest) {
        // todo: implement
        log.debug("Aborting agent session: ${request.aggregationId}: not implemented yet")
    }

    private fun reject(r: RejectionReason.Enum) = eligibilityEvalTaskResponse {
        retryWindowIfRejected = makeRejectionRetry()
        rejectionInfo = rejectionInfo {
            reason = r
        }
    }

    private fun makeRejectionRetry() = retryWindow {
        delayMin = duration { seconds = ctx.eligibilityRejectDelayMin.seconds }
        delayMax = duration { seconds = ctx.eligibilityRejectDelayMax.seconds }
    }

    private fun startAgentSessionWorkflow(iterations: List<Pair<String, FederatedIteration>>): WorkflowExecution {
        val context = AgentSessionContext(
            eligibleTasks = iterations.map { (iterId, iter) ->
                AgentTask(
                    taskId = iter.taskId,
                    iterationId = iterId,
                    computation = iter.computation,
                    storage = iter.storage
                )
            },
            startToAssignTimeout = ctx.startToAssignTimeout,
            assignToSubmitTimeout = ctx.assignToSubmitTimeout,
        )

        return WorkflowClient.start {
            val options = WorkflowOptions.newBuilder().setTaskQueue(ASSIGNMENT_TASK_QUEUE).build()
            client.newWorkflowStub(AgentSessionWorkflow::class.java, options).execute(context)
        }
    }

    private fun expandPopulation(population: String) = population.split("/")
        .filter { it.isNotEmpty() }
        .scan("") { acc, part -> "$acc/$part" }
        .drop(1)

    private fun makeQuery(populations: List<String>): String {
        val populationExpr = populations.joinToString(", ") { "'$it'" }
        return """
            WorkflowType = 'FederatedIterationWorkflow' AND
            $SA_POPULATION IN ($populationExpr) AND 
            $SA_ASSIGNABLE = true AND 
            ExecutionStatus = 'Running'
        """.trimIndent()
    }

    private suspend fun searchActiveIterations(
        query: String, version: Version, population: String
    ) = withContext(Dispatchers.IO) {
        log.debug("Searching for eligible tasks: ${query.replace("\n", " ")}")
        val iterations = client.listExecutions(query).map {
            val iteration = client.newWorkflowStub(
                FederatedIterationWorkflow::class.java,
                it.execution.workflowId
            )
            Pair(it.execution.workflowId, iteration.describe())
        }.filter { (iterationId, task) ->
            val taskVersion = task.population.version
            val matched = version in taskVersion.min..taskVersion.max
            log.debug(
                "Iteration {} (task {}/[{}])matched ({}) to agent from '{}' by version: {} <=> {}",
                iterationId,
                task.taskId,
                task.iterationNumber,
                matched,
                population,
                version,
                taskVersion
            )

            matched
        }.toList()

        log.debug("Found {} tasks with population '{}'", iterations.size, population)
        return@withContext iterations
    }

    private fun makeEligibilitySpec(iterations: List<Pair<String, FederatedIteration>>) = populationEligibilitySpec {
        iterations.forEachIndexed { index, (_, iteration) ->
            val policyStartIndex = eligibilityPolicies.size
            iteration.computation.policy.agentSeparation?.let { policy ->
                eligibilityPolicies.add(eligibilityPolicyEvalSpec {
                    name = "MinimumSeparationPolicy-${index}"
                    minSepPolicy = minimumSeparationPolicy {
                        currentIndex = iteration.iterationNumber
                        minimumSeparation = policy.iterationDelta
                    }
                })
            }

            iteration.computation.policy.dataAvailability?.let { policy ->
                eligibilityPolicies.add(eligibilityPolicyEvalSpec {
                    name = "DataAvailabilityPolicy-${index}"
                    dataAvailabilityPolicy = dataAvailabilityPolicy {
                        minExampleCount = policy.minCount
                        selector = exampleSelector {
                            collectionUri = policy.datasetUri
                        }
                    }
                })
            }

            val policyEndIndex = eligibilityPolicies.size
            taskInfo.add(taskInfo {
                taskName = iteration.taskId
                taskAssignmentMode = TaskAssignmentMode.TASK_ASSIGNMENT_MODE_MULTIPLE
                eligibilityPolicyIndices.addAll(policyStartIndex until policyEndIndex)
            })
        }
    }

    private fun toSource(ref: ArtifactReference, storage: ArtifactStorageType) = resource {
        when (storage) {
            is ArtifactStorageType.InPlace -> inlineResource = inlineResource {
                data = ref.inplaceContent?.toByteArray()?.toByteString()
                    ?: throw IllegalArgumentException("No inplace content")
            }

            is ArtifactStorageType.Gcs -> uri = storage.resolve(ref)
            // todo: modify agent to allow file paths and inplace content
            else -> throw IllegalArgumentException("Unsupported storage type: ${storage::class.simpleName}")
        }
    }

    private fun toTarget(ref: ArtifactReference, storage: ArtifactStorageType) = byteStreamResource {
        // @note prefix "/upload/v1/media/" is always applied to the target result
        // <targetUriPrefix>/upload/v1/media/<resourceName>
        when (storage) {
            is ArtifactStorageType.Gcs -> dataUploadForwardingInfo = forwardingInfo {
                targetUriPrefix = storage.hostPrefix()
            }

            // todo: modify agent to allow file paths and inplace content
            else -> throw IllegalArgumentException("Unsupported storage type: ${storage::class.simpleName}")
        }

        resourceName = ref.path
    }
}