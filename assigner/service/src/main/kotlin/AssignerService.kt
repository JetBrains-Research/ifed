package org.jetbrains.ifed.assigner.service

import com.google.longrunning.Operation
import com.google.protobuf.Any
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
                val request = call.receive<EligibilityEvalTaskRequest>()
                request.populationName
                val response = eligibilityEvalTaskResponse {
                    sessionId = "test-task-id"

                    //taskId = core.createTask(request.task)
                }

                call.respond(response)
            }
            post("/v1/populations/{population_name}/taskassignments/{session_id}:start") {
                val response = Operation.newBuilder().apply {
                    name = "operations/${UUID.randomUUID()}"
                    done = true
                    metadata = Any.pack(startTaskAssignmentMetadata {})
                    response = Any.pack(startTaskAssignmentResponse {
                        rejectionInfo = rejectionInfo { }
                    })
                }.build()
                call.respond(response)
            }
        }
    }

    override fun temporalJobs(worker: Worker) {
        worker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
    }
}