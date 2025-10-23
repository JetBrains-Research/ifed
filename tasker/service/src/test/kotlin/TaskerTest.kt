package org.jetbrains.ifed.tasker.service

import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.protobuf.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.tasker.api.proto.*
import org.jetbrains.ifed.tasker.api.service.ComputationCore
import org.jetbrains.ifed.tasker.temporal.TemporalContext
import org.jetbrains.ifed.tasker.temporal.TemporalCore
import org.jetbrains.ifed.workflow.temporal.server.WorkflowServer
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path


// todo: read about extensions: https://junit.org/junit5/docs/current/user-guide/#extensions-registration-programmatic
// todo: use TestWorkflowExtension/TestActivityExtension
@Testcontainers
class TaskerTest {
    companion object {
        @OptIn(ExperimentalSerializationApi::class)
        val client = HttpClient(CIO) {
            install(ContentNegotiation) {
                protobuf()
            }
        }

        @JvmStatic
        @AfterAll
        fun tearDownAll() {
            client.close()
        }

        val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))
    }

    fun createTaskRequest(pop: String) = createTaskRequest {
        task = task {
            population = population {
                name = pop
                cardinality = range {
                    start = 1
                    end = 10
                }
            }
            computation = computation {
                iterationCount = 5
            }
        }
    }

    @Test
    fun testHealthCheck() = runTest {
        class DummyCore : ComputationCore {
            override fun createTask(spec: Task) = TODO("Not yet implemented")
            override fun findTask(taskId: String) = TODO("Not yet implemented")
        }

        val core = DummyCore()
        TaskerServer(core).use { server ->
            val port = server.port()
            val response = client.get("http://localhost:$port/")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("Ok", response.bodyAsText())
        }
    }

    @Test
    fun testTaskWorkflow() = runTest {
        val workflowServer = WorkflowServer(rootDir).also { it.start() }
        val core = TemporalCore(
            TemporalContext(
                serverEndpoint = workflowServer.endpoint,
                taskQueue = "test-queue",
            )
        )

        val tasker = TaskerServer(core)
        try {
            val port = tasker.port()
            val request = createTaskRequest(pop = "test-population")
            val response = client.post("http://localhost:$port/api/v1/tasks/") {
                contentType(ContentType.Application.ProtoBuf)
                setBody(request.toByteArray())
            }

            assertEquals(HttpStatusCode.OK, response.status)
            val taskResponse = CreateTaskResponse.parseFrom(response.readRawBytes())
            assertNotNull(taskResponse.taskId)
            assertTrue(taskResponse.taskId.isNotEmpty())

            val responseStatus = client.get("http://localhost:$port/api/v1/tasks/${taskResponse.taskId}") {
                contentType(ContentType.Application.ProtoBuf)
            }

            assertEquals(HttpStatusCode.OK, responseStatus.status)
            val taskStatus = TaskStatusResponse.parseFrom(responseStatus.readRawBytes())
            println("Task status: $taskStatus")

        } finally {
            tasker.close()
            core.close()
            workflowServer.stop()
        }
    }
}