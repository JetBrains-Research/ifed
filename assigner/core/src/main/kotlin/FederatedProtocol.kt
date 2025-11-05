package org.jetbrains.ifed.assigner.core

import com.google.protobuf.duration
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import org.jetbrains.ifed.assigner.api.AgentSessionContext
import org.jetbrains.ifed.assigner.api.AgentSessionWorkflow
import org.jetbrains.ifed.assigner.api.Constants
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpec.TaskInfo.TaskAssignmentMode
import org.jetbrains.ifed.assigner.api.proto.PopulationEligibilitySpecKt.taskInfo
import org.jetbrains.ifed.assigner.api.proto.ResourceKt.inlineResource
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

    fun requestEligibleTasks(request: EligibilityEvalTaskRequest): EligibilityEvalTaskResponse {
        val populations = request.populationName.split("/")
            .asSequence()
            .filter { it.isNotEmpty() }
            .runningFold("") { acc, part -> "$acc/$part" }
            .drop(1)
            .joinToString(", ") { "'$it'" }

        if (populations.isEmpty()) {
            log.debug("No population set")
            return eligibilityEvalTaskResponse { }
        }

        val query = """
            WorkflowType = 'FederatedIterationWorkflow' AND
            Population IN ($populations) AND 
            Assignable = true AND 
            ExecutionStatus = 'Running'
        """.trimIndent()

        log.debug("Searching for eligible iterations: $query")
        val iterations = client.listExecutions(query).map {
            val iteration = client.newWorkflowStub(
                FederatedIterationWorkflow::class.java,
                it.execution.workflowId
            )
            Pair(it.execution.workflowId, iteration.describe())
        }.filter { (iterationId, spec) ->
            val agentVersion = Version.parse(request.clientVersion.versionCode)
            val populationVersion = spec.population.version
            val matched = agentVersion in populationVersion.min..populationVersion.max
            log.debug(
                "Iteration {} (task {}/[{}]) matched ({}) to agent from '{}' by version: {} <=> {}",
                iterationId,
                spec.taskId,
                spec.iterationNumber,
                matched,
                request.populationName,
                agentVersion,
                populationVersion
            )

            matched
        }.toList()

        if (iterations.isEmpty()) {
            log.debug("No iterations found for {}", request.populationName)
            return eligibilityEvalTaskResponse { }
        }

        log.debug("Found {} iterations for {}", iterations.size, request.populationName)
        val context = AgentSessionContext(
            eligibleIterationIds = iterations.map { it.first }.toSet(),
            startToAssignTimeout = ctx.startToAssignTimeout,
            assignToSubmitTimeout = ctx.assignToSubmitTimeout,
        )

        val session = WorkflowClient.start {
            val options = WorkflowOptions.newBuilder().setTaskQueue(Constants.ASSIGNMENT_TASK_QUEUE).build()
            client.newWorkflowStub(AgentSessionWorkflow::class.java, options).execute(context)
        }

        val eligibilitySpec = populationEligibilitySpec {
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

        return eligibilityEvalTaskResponse {
            sessionId = session.workflowId
            retryWindowIfAccepted = retryWindow {
                delayMin = duration { seconds = ctx.eligibilityAcceptDelayMin.seconds }
                delayMax = duration { seconds = ctx.eligibilityAcceptDelayMax.seconds }
            }
            retryWindowIfRejected = retryWindow {
                delayMin = duration { seconds = ctx.eligibilityRejectDelayMin.seconds }
                delayMax = duration { seconds = ctx.eligibilityRejectDelayMax.seconds }
            }
            taskAssignmentForwardingInfo = forwardingInfo {
                targetUriPrefix = ctx.gatewayEndpoint
            }
            eligibilityEvalTask = eligibilityEvalTask {
                populationEligibilitySpec = resource {
                    inlineResource = inlineResource {
                        data = eligibilitySpec.toByteString()
                    }
                }
            }
        }
    }

    fun assignTasks(request: PerformMultipleTaskAssignmentsRequest) = performMultipleTaskAssignmentsResponse {
        // todo: implement
        taskAssignments.add(
            taskAssignment {
                this.sessionId = request.sessionId
            }
        )
    }

    fun startDataUpload(request: StartAggregationDataUploadRequest) = startAggregationDataUploadResponse {
        // todo get url to upload
        /*
        response = aggregations_pb2.StartAggregationDataUploadResponse(
            aggregation_protocol_forwarding_info=self._forwarding_info,
            resource=common_pb2.ByteStreamResource(
                data_upload_forwarding_info=self._forwarding_info, resource_name=upload_name
            ),
            client_token=client_token,
        )
         */
    }

    fun submitTaskResult(request: SubmitAggregationResultRequest) = submitAggregationResultResponse {
        // todo: implement
    }

    fun abortTask(request: AbortAggregationRequest) = abortAggregationResponse {
        // todo: implement
    }
}