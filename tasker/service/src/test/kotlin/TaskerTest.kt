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
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path


@Testcontainers
class TaskerTest {
    companion object {
        val server = TaskerServer()

        @OptIn(ExperimentalSerializationApi::class)
        val client = HttpClient(CIO) {
            install(ContentNegotiation) {
                protobuf()
            }
        }

        @JvmStatic
        @BeforeAll
        fun setUpAll() {
            server.start()
        }

        @JvmStatic
        @AfterAll
        fun tearDownAll() {
            client.close()
            server.close()
        }

        val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))
    }

    /*@Container
    val workflowServer = WorkflowServer(rootDir)*/

    @Test
    fun testHealthCheck() = runTest {
        val port = server.port()
        val response = client.get("http://localhost:$port/")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Ok", response.bodyAsText())
    }

    @Test
    fun testTaskCreation() = runTest {
        val port = server.port()

        val request = createTaskRequest {
            population = population {
                name = "test-population"
                cardinality = range {
                    start = 1
                    end = 10
                }
            }
            computation = computation {
                iterationCount = 5
            }
        }

        val response = client.post("http://localhost:$port/api/v1/tasks/") {
            contentType(ContentType.Application.ProtoBuf)
            setBody(request.toByteArray())
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val taskResponse = CreateTaskResponse.parseFrom(response.readRawBytes())
        assertNotNull(taskResponse.taskId)
        assertTrue(taskResponse.taskId.isNotEmpty())
    }
}