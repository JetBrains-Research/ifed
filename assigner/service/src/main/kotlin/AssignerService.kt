package org.jetbrains.ifed.assigner.service

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.assigner.api.Constants
import org.jetbrains.ifed.assigner.api.proto.CreateTaskRequest
import org.jetbrains.ifed.assigner.api.proto.createTaskResponse
import org.jetbrains.ifed.assigner.core.AgentSessionWorkflowImpl
import org.jetbrains.ifed.common.starter.WorkerService
import org.slf4j.LoggerFactory

class AssignerService(ctx: AssignerContext) : WorkerService(
    serviceName = "Driver",
    port = ctx.port,
    temporalEndpoint = ctx.temporalEndpoint,
    taskQueue = Constants.ASSIGNMENT_TASK_QUEUE,
    log = LoggerFactory.getLogger(AssignerService::class.java)
) {
    override fun Application.httpRoutes() {
        routing {
            route("/api/v1/tasks") {
                post {
                    val request = call.receive<CreateTaskRequest>()
                    val response = createTaskResponse {
                        taskId = "test-task-id"
                        //taskId = core.createTask(request.task)
                    }

                    call.respond(response)
                }
                /*get("/{task-id}") {
                    val taskId = call.parameters["task-id"]
                    if (taskId == null) {
                        call.respondText("Task ID is required")
                        return@get
                    }

                    val task = core.findTask(taskId)
                    if (task == null) {
                        call.respondText("Task $taskId not found")
                        call.respond(404)
                        return@get
                    }

                    val response = taskStatusResponse {
                        //status = task.status()
                    }

                    call.respond(response.toByteArray())
                }*/
            }
        }
    }

    override fun temporalJobs(worker: Worker) {
        worker.registerWorkflowImplementationTypes(AgentSessionWorkflowImpl::class.java)
    }
}