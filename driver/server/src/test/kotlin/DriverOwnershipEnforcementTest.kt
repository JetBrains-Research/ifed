import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.routing.*
import io.temporal.client.WorkflowNotFoundException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.driver.service.driverRoutes
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.util.concurrent.atomic.AtomicReference

// Route layer only (no Temporal): principal A's tasks are invisible to B as 404, never 403.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DriverOwnershipEnforcementTest {

    companion object {
        // The principal is the gateway-supplied email.
        private const val OWNER = "alice@example.com"
        private const val STRANGER = "bob@example.com"
        private const val OWNED_TASK_ID = "task-owned-by-alice"
        private const val FOREIGN_TASK_ID = "task-owned-by-someone-else"
    }

    // Mirrors DriverCore.assertOwner: anything not owned by the caller throws WorkflowNotFoundException.
    private val capturedAbortPrincipal = AtomicReference<String?>()
    private val capturedUploadsPrincipal = AtomicReference<String?>()

    private val ownershipCheckingDriver = object : ScopedDriver {
        override suspend fun createTask(task: FederatedTask, principal: String): FederatedTaskStatus =
            FederatedTaskStatus(taskId = OWNED_TASK_ID, result = null, error = null)

        override suspend fun getTaskStatus(taskId: String, principal: String): FederatedTaskStatus =
            when {
                taskId == OWNED_TASK_ID && principal == OWNER ->
                    FederatedTaskStatus(taskId = taskId, result = null, error = null)
                else -> throw workflowNotFound(taskId)
            }

        override suspend fun abortTask(taskId: String, force: Boolean, principal: String): FederatedTaskStatus {
            capturedAbortPrincipal.set(principal)
            return when {
                taskId == OWNED_TASK_ID && principal == OWNER ->
                    FederatedTaskStatus(taskId = taskId, result = null, error = null, cancelled = true)
                else -> throw workflowNotFound(taskId)
            }
        }

        override suspend fun getUploads(targets: List<String>, principal: String): ArtifactUploadResponse {
            capturedUploadsPrincipal.set(principal)
            return ArtifactUploadResponse(
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                uploads = emptyMap(),
            )
        }

        private fun workflowNotFound(taskId: String) = WorkflowNotFoundException(
            io.temporal.api.common.v1.WorkflowExecution.newBuilder().setWorkflowId(taskId).build(),
            "FederatedTaskWorkflow",
            RuntimeException("not found or owner mismatch"),
        )
    }

    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private var port: Int = 0
    private lateinit var client: HttpClient

    private val mapper = jacksonObjectMapper()
        .registerKotlinModule()
        .registerModule(durationModule)
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    @BeforeAll
    fun setUp() {
        server = embeddedServer(Netty, port = 0) {
            install(ContentNegotiation) {
                jackson {
                    registerKotlinModule()
                    registerModule(durationModule)
                    configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                }
            }
            routing { driverRoutes(ownershipCheckingDriver, requirePrincipal = true) }
        }.start(wait = false)
        port = runBlocking { server.engine.resolvedConnectors().first().port }
        client = HttpClient(CIO)
    }

    @AfterAll
    fun tearDown() {
        client.close()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
    }

    // --- helper: GET /driver/v1/tasks/{id} ---

    private suspend fun getStatus(taskId: String, principal: String?): HttpResponse =
        client.get("http://localhost:$port/driver/v1/tasks/$taskId") {
            if (principal != null) header("X-Auth-Request-Email", principal)
        }

    // --- helper: POST /driver/v1/tasks/{id}:cancel ---

    private suspend fun cancel(taskId: String, principal: String?): HttpResponse =
        client.post("http://localhost:$port/driver/v1/tasks/$taskId:cancel") {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(mapOf("force" to false)))
            if (principal != null) header("X-Auth-Request-Email", principal)
        }

    // --- 401: all task-scoped routes fail-closed without a principal ---

    @Test
    fun `GET task status without principal header returns 401`() = runTest {
        val response = getStatus(OWNED_TASK_ID, principal = null)
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `POST cancel without principal header returns 401`() = runTest {
        val response = cancel(OWNED_TASK_ID, principal = null)
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `GET uploads without principal header returns 401`() = runTest {
        val response = client.get("http://localhost:$port/driver/v1/uploads?target=plan.pb")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `POST tasks without principal header returns 401`() = runTest {
        val response = client.post("http://localhost:$port/driver/v1/tasks") {
            contentType(ContentType.Application.Json)
            setBody("{}")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    // --- ownership: owner can access their task ---

    @Test
    fun `owner can read their task status`() = runTest {
        val response = getStatus(OWNED_TASK_ID, principal = OWNER)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `owner can cancel their task`() = runTest {
        val response = cancel(OWNED_TASK_ID, principal = OWNER)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    // --- ownership: stranger gets 404, never 403 ---

    @Test
    fun `stranger reading another principal's task gets 404 not 403`() = runTest {
        val response = getStatus(OWNED_TASK_ID, principal = STRANGER)
        assertEquals(HttpStatusCode.NotFound, response.status,
            "ownership mismatch must surface as 404, not 403 (no existence disclosure)")
        assertNotEquals(HttpStatusCode.Forbidden, response.status)
    }

    @Test
    fun `stranger cancelling another principal's task gets 404 not 403`() = runTest {
        val response = cancel(OWNED_TASK_ID, principal = STRANGER)
        assertEquals(HttpStatusCode.NotFound, response.status,
            "ownership mismatch on abort must surface as 404, not 403")
        assertNotEquals(HttpStatusCode.Forbidden, response.status)
    }

    // --- ownership: non-existent id gets 404 regardless of who asks ---

    @Test
    fun `reading a non-existent task id returns 404`() = runTest {
        val response = getStatus(FOREIGN_TASK_ID, principal = OWNER)
        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    @Test
    fun `cancelling a non-existent task id returns 404`() = runTest {
        val response = cancel(FOREIGN_TASK_ID, principal = OWNER)
        assertEquals(HttpStatusCode.NotFound, response.status)
    }

    // --- uploads: route resolves the principal (3c regression guard) ---

    @Test
    fun `uploads route passes the caller principal to getUploads`() = runTest {
        capturedUploadsPrincipal.set(null)
        val response = client.get("http://localhost:$port/driver/v1/uploads?target=plan.pb") {
            header("X-Auth-Request-Email", OWNER)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(OWNER, capturedUploadsPrincipal.get(),
            "uploads route must resolve and forward the caller principal")
    }

    @Test
    fun `uploads route passes a different principal correctly`() = runTest {
        capturedUploadsPrincipal.set(null)
        val response = client.get("http://localhost:$port/driver/v1/uploads?target=plan.pb") {
            header("X-Auth-Request-Email", STRANGER)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(STRANGER, capturedUploadsPrincipal.get())
    }

    // --- cancel route passes the caller principal correctly ---

    @Test
    fun `cancel route passes the caller principal to abortTask`() = runTest {
        capturedAbortPrincipal.set(null)
        cancel(OWNED_TASK_ID, principal = OWNER)
        assertEquals(OWNER, capturedAbortPrincipal.get(),
            "cancel route must forward the caller principal for ownership checks")
    }
}
