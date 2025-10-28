package org.jetbrains.ifed.tasker.service

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.ifed.tasker.api.proto.CreateTaskRequest
import org.jetbrains.ifed.tasker.api.proto.createTaskResponse
import org.jetbrains.ifed.tasker.api.proto.taskStatusResponse
import org.jetbrains.ifed.tasker.api.service.ComputationCore

// todo: split roles more explicitly: ComputationCore, AssignmentCore, AggregationCore, ...
fun Application.routes(core: ComputationCore) {
    routing {
        route("/api/v1/tasks") {
            post("/") {
                val request = call.receive<CreateTaskRequest>()
                val response = createTaskResponse {
                    //taskId = core.createTask(request.task)
                }
                call.respond(response.toByteArray())
            }
            get("/{task-id}") {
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
            }
        }
    }
}