package org.jetbrains.ifed.assigner.service

import com.google.longrunning.Operation
import com.google.protobuf.Any
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.assigner.api.Constants
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.common.starter.WorkerService
import org.slf4j.LoggerFactory
import java.util.*

class AssignerService(ctx: AssignerContext) : WorkerService(
    serviceName = "Assigner",
    port = ctx.port,
    temporalEndpoint = ctx.temporalEndpoint,
    taskQueue = Constants.ASSIGNMENT_TASK_QUEUE,
    log = LoggerFactory.getLogger(AssignerService::class.java)
) {
    // todo: what to do with hierarchical populations?
    override fun Application.httpRoutes() {
        routing {
            post("/v1/eligibilityevaltasks/{population_name}:request") {
                val populationName = call.parameters["population_name"]!!
                val request = call.receive<EligibilityEvalTaskRequest>()
                validateEq(populationName, request.populationName) ?: return@post
                call.respond(requestEligibleTasks(request))
            }
            post("/v1/populations/{population_name}/eligibilityevaltasks/{session_id}:reportresult") {
                call.respond(reportEligibilityEvalTaskResultResponse { })
            }
            post("/v1/populations/{population_name}/taskassignments/{session_id}:start") {
                call.respond(Operation.newBuilder().apply {
                    name = "operations/${UUID.randomUUID()}"
                    done = true
                    metadata = Any.pack(startTaskAssignmentMetadata {})
                    response = Any.pack(startTaskAssignmentResponse { rejectionInfo = rejectionInfo { } })
                }.build())
            }
            post("/v1/populations/{population_name}/taskassignments/{session_id}:performmultiple") {
                val sessionId = call.parameters["session_id"]!!
                val request = call.receive<PerformMultipleTaskAssignmentsRequest>()
                validateEq(request.sessionId, sessionId) ?: return@post
                call.respond(assignTasks(request))
            }
            post("/v1/populations/{population_name}/taskassignments/{session_id}:reportresult") {
                call.respond(reportTaskResultResponse {})
            }
            post("/v1/aggregations/{aggregation_id}/clients/{authorization_token}:startdataupload") {
                val aggregationId = call.parameters["aggregation_id"]!!
                val authorizationToken = call.parameters["authorization_token"]!!
                val request = call.receive<StartAggregationDataUploadRequest>()
                validateEq(aggregationId, request.aggregationId) ?: return@post
                validateEq(authorizationToken, request.authorizationToken) ?: return@post
                call.respond(startDataUpload(request))
            }
            post("/v1/aggregations/{aggregation_id}/clients/{client_token}:submit") {
                val aggregationId = call.parameters["aggregation_id"]!!
                val clientToken = call.parameters["client_token"]!!
                val request = call.receive<SubmitAggregationResultRequest>()
                validateEq(aggregationId, request.aggregationId) ?: return@post
                validateEq(clientToken, request.clientToken) ?: return@post
                call.respond(submitTaskResult(request))
            }
            post("/v1/aggregations/{aggregation_id}/clients/{client_token}:abort") {
                val aggregationId = call.parameters["aggregation_id"]!!
                val clientToken = call.parameters["client_token"]!!
                val request = call.receive<AbortAggregationRequest>()
                validateEq(aggregationId, request.aggregationId) ?: return@post
                validateEq(clientToken, request.clientToken) ?: return@post
                call.respond(abortTask(request))
            }
        }
    }

    override fun temporalJobs(worker: Worker) {
        worker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
    }

    private suspend fun <T> RoutingContext.validateEq(lhs: T, rhs: T): Unit? {
        if (lhs != rhs) {
            call.respond(HttpStatusCode.BadRequest)
            call.respondText("Request validation failed: $lhs != $rhs")
            return null
        }

        return Unit
    }

    private fun requestEligibleTasks(req: EligibilityEvalTaskRequest) = eligibilityEvalTaskResponse {
        val searchQuery = "PopulationName='${req.populationName}' AND ExecutionStatus='Running'"

        //
        /*
        - [find] all running ComputationIterationWorkflow by population & assignable status
        - [query] policies
        - wf = start AgentAssignmentWorkflow([iterations], timers)
        - return wf.workflowId as sessionId
         */
        sessionId = "test-task-id"
        //taskId = core.createTask(request.task)
    }

    private fun assignTasks(req: PerformMultipleTaskAssignmentsRequest) = performMultipleTaskAssignmentsResponse {
        // todo: implement
        taskAssignments.add(
            taskAssignment {
                this.sessionId = req.sessionId
            }
        )
    }

    private fun startDataUpload(req: StartAggregationDataUploadRequest) = startAggregationDataUploadResponse {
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

    private fun submitTaskResult(req: SubmitAggregationResultRequest) = submitAggregationResultResponse {
        // todo: implement
    }

    private fun abortTask(req: AbortAggregationRequest) = abortAggregationResponse {
        // todo: implement
    }
}