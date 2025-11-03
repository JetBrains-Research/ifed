package org.jetbrains.ifed.driver.service

import io.ktor.server.application.*
import io.ktor.server.routing.*
import io.temporal.worker.Worker
import org.jetbrains.ifed.common.starter.WorkerService
import org.jetbrains.ifed.driver.api.Constants
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.driver.core.FederatedTaskWorkflowImpl
import org.slf4j.LoggerFactory

class DriverService(ctx: DriverContext) : WorkerService(
    serviceName = "Driver",
    port = ctx.port,
    temporalEndpoint = ctx.temporalEndpoint,
    taskQueue = Constants.DRIVER_TASK_QUEUE,
    log = LoggerFactory.getLogger(DriverService::class.java)
) {
    override fun Application.httpRoutes() {
        routing {
            route("/api/v1/tasks") {
                post {
                    /*val request = call.receive<CreateTaskRequest>()
                    val response = createTaskResponse {
                        taskId = "test-task-id"
                        //taskId = core.createTask(request.task)
                    }

                    call.respond(response)*/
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
        worker.registerWorkflowImplementationTypes(
            FederatedTaskWorkflowImpl::class.java,
            FederatedIterationWorkflowImpl::class.java,
        )
    }
}