package org.jetbrains.ifed.tasker.service

import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import org.jetbrains.ifed.tasker.api.proto.CreateTaskRequest
import org.jetbrains.ifed.tasker.api.proto.createTaskResponse
import java.util.*

fun Application.routes() {
    routing {
        route("/api/v1/tasks") {
            post("/") {
                val request = call.receive<CreateTaskRequest>()
                // todo: start task in temporal
                val response = createTaskResponse {
                    this.taskId = UUID.randomUUID().toString()
                }

                call.respond(response)
            }
            get("/{task-id}") {
                val taskId = call.parameters["task-id"]
                // todo: find in temporal task by id
                call.respondText("Task $taskId")
            }
        }
    }
}