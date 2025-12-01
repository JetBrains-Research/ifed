package org.jetbrains.ifed.assigner.service

import com.google.longrunning.Operation
import com.google.protobuf.Any
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import kotlinx.io.bytestring.ByteString
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.api.temporal.Constants
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.assigner.core.FederatedProtocol
import org.jetbrains.ifed.assigner.core.STORAGE_SPEC_HEADER
import org.jetbrains.ifed.common.worker.WorkerService
import org.slf4j.LoggerFactory
import java.util.*

class AssignerService(ctx: AssignerContext) : WorkerService(
  serviceName = "Assigner",
  port = ctx.port,
  temporalEndpoint = ctx.temporalEndpoint,
  taskQueue = Constants.ASSIGNMENT_TASK_QUEUE,
  log = LoggerFactory.getLogger(AssignerService::class.java)
) {
  private val protocol = FederatedProtocol(ctx.protocol, client)

  override fun Application.httpRoutes() {
    routing {
      route("/v1") {
        post("/eligibilityevaltasks/{population_name}:request") {
          val request = call.receive<EligibilityEvalTaskRequest>().copy {
            populationName = call.parameters["population_name"]!!
          }

          call.respond(protocol.requestEligibleTasks(request))
        }
        post("/populations/{population_name}/eligibilityevaltasks/{session_id}:reportresult") {
          call.respond(reportEligibilityEvalTaskResultResponse { })
        }
        post("/populations/{population_name}/taskassignments/{session_id}:start") {
          call.respond(Operation.newBuilder().apply {
            name = "operations/${UUID.randomUUID()}"
            done = true
            metadata = Any.pack(startTaskAssignmentMetadata {})
            response = Any.pack(startTaskAssignmentResponse { rejectionInfo = rejectionInfo { } })
          }.build())
        }
        post("populations/{population_name}/taskassignments/{session_id}:performmultiple") {
          val request = call.receive<PerformMultipleTaskAssignmentsRequest>().copy {
            sessionId = call.parameters["session_id"]!!
          }

          call.respond(protocol.assignTasks(request))
        }
        post("/populations/{population_name}/taskassignments/{session_id}:reportresult") {
          call.respond(reportTaskResultResponse {})
        }
        post("/aggregations/{aggregation_id}/clients/{authorization_token}:startdataupload") {
          val request = startAggregationDataUploadRequest {
            aggregationId = call.parameters["aggregation_id"]!!
            authorizationToken = call.parameters["authorization_token"]!!
          }

          call.respond(Operation.newBuilder().apply {
            name = "operations/${UUID.randomUUID()}"
            done = true
            metadata = Any.newBuilder()
              .setTypeUrl("type.googleapis.com/google.internal.federatedcompute.v1.StartAggregationDataUploadMetadata")
              .setValue(startAggregationDataUploadMetadata {}.toByteString())
              .build()
            response = Any.newBuilder()
              .setTypeUrl("type.googleapis.com/google.internal.federatedcompute.v1.StartAggregationDataUploadResponse")
              .setValue(protocol.startDataUpload(request).toByteString())
              .build()
          }.build())
        }
        post("/aggregations/{aggregation_id}/clients/{client_token}:submit") {
          val request = call.receive<SubmitAggregationResultRequest>().copy {
            aggregationId = call.parameters["aggregation_id"]!!
            clientToken = call.parameters["client_token"]!!
          }

          protocol.submitTaskResult(request)
          call.respond(submitAggregationResultResponse {})
        }
        post("/aggregations/{aggregation_id}/clients/{client_token}:abort") {
          val request = call.receive<AbortAggregationRequest>().copy {
            aggregationId = call.parameters["aggregation_id"]!!
            clientToken = call.parameters["client_token"]!!
          }

          protocol.abortTask(request)
          call.respond(abortAggregationResponse {})
        }
      }
      post("/upload/v1/media/{artifact_path...}") {
        val artifactPath = call.parameters.getAll("artifact_path")?.joinToString("/")
          ?: throw IllegalArgumentException("No path")
        val storageSpec = call.request.headers[STORAGE_SPEC_HEADER]!!.toByteArray()
        val bytes = ByteString(call.receive<ByteArray>())
        protocol.upload(artifactPath, bytes, storageSpec)
        call.respond(HttpStatusCode.OK)
      }
      route("/v2") {
        //
      }
    }
  }

  override fun temporalJobs(worker: Worker) {
    worker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
  }
}
