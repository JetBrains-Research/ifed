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
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

// Lightweight validation tests for POST /driver/v1/tasks — no Temporal required.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DriverValidationTest {

    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private var serverPort: Int = 0
    private lateinit var client: HttpClient

    private val mapper = jacksonObjectMapper()
        .registerKotlinModule()
        .registerModule(durationModule)
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private val stubDriver = object : DriverApi {
        override suspend fun createTask(task: FederatedTask): FederatedTaskStatus =
            FederatedTaskStatus(taskId = "stub", result = null, error = null)

        override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus =
            FederatedTaskStatus(taskId = taskId, result = null, error = null)

        override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus =
            FederatedTaskStatus(taskId = taskId, result = null, error = null, cancelled = true)

        override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse =
            ArtifactUploadResponse(
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                uploads = emptyMap(),
            )

        override suspend fun submitRound(taskId: String, input: RoundInputRequest) {
            if (taskId == "reject-round") throw RoundRejectedException("ROUND_IN_PROGRESS", "round in progress")
            // otherwise accepted (202)
        }

        override suspend fun getRound(taskId: String, iteration: Long): RoundStatusResponse {
            if (taskId == "expired-round") throw RoundResultExpiredException(iteration, "expired")
            return RoundStatusResponse(
                iteration = iteration, ready = true,
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                targetState = ArtifactReference("p", "c"),
            )
        }
    }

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
            routing { driverRoutes(stubDriver) }
        }.start(wait = false)
        serverPort = runBlocking { server.engine.resolvedConnectors().first().port }
        client = HttpClient(CIO)
    }

    @AfterAll
    fun tearDown() {
        client.close()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
    }

    private fun validTask(
        runtimeVersion: String? = null,
        iterationCount: Long? = 1,
        interactive: Boolean = false,
        taskId: String? = null,
        idleDeadlineSeconds: Long? = null,
        roundRetentionDays: Long? = null,
    ): FederatedTask = FederatedTask(
        population = Population(
            name = "test/pop",
            cardinality = 1,
            version = VersionRange.of("1.*"),
        ),
        computation = Computation(
            engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
            workDir = "work",
            serverPlan = ArtifactReference(path = "plan.pb", checksum = ""),
            agentPlan = ArtifactReference(path = "plan.pb", checksum = ""),
            sourceState = null,
            policy = ComputationPolicy(
                dataAvailability = emptyList(),
                assignSeparation = AssignSeparationPolicy(iterationDelta = 0),
                require = Requirements(runtimeVersion = runtimeVersion),
            ),
        ),
        iterationCount = iterationCount,
        interactive = interactive,
        taskId = taskId,
        idleDeadlineSeconds = idleDeadlineSeconds,
        roundRetentionDays = roundRetentionDays,
    )

    private suspend fun postRound(taskId: String, iteration: Long, path: String = "s.state"): HttpResponse {
        val url = "http://localhost:$serverPort/driver/v1/tasks/$taskId/rounds"
        return client.post(url) {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(RoundInputRequest(iteration = iteration, path = path, checksum = "c", useInit = false)))
        }
    }

    private suspend fun getRound(taskId: String, iteration: Long): HttpResponse =
        client.get("http://localhost:$serverPort/driver/v1/tasks/$taskId/rounds/$iteration")

    private suspend fun postTask(task: FederatedTask): HttpResponse {
        val url = "http://localhost:$serverPort/driver/v1/tasks"
        return client.post(url) {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(task))
        }
    }

    private suspend fun postCancel(taskId: String, force: Boolean): HttpResponse {
        val url = "http://localhost:$serverPort/driver/v1/tasks/$taskId:cancel"
        return client.post(url) {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(mapOf("force" to force)))
        }
    }

    @Test
    fun `POST task-id colon cancel route is matched by Ktor not 404`() = runTest {
        // Asserts the colon-suffix param route actually binds — locks the Ktor routing question.
        val response = postCancel("some-known-id", force = false)
        val status = response.status
        assert(status != HttpStatusCode.NotFound) {
            "ROUTE FAILURE: POST /driver/v1/tasks/{task-id}:cancel returned 404. " +
                "The compound colon-suffix param segment does NOT work on Ktor 3.0.1. " +
                "DriverService and DriverClient MUST switch to /{task-id}/cancel together."
        }
        assertEquals(HttpStatusCode.OK, status)
    }

    @Test
    fun `POST task-id colon cancel routes to abortTask with correct taskId`() = runTest {
        val response = postCancel("my-task-42", force = false)
        assertEquals(HttpStatusCode.OK, response.status)
        val body = mapper.readTree(response.bodyAsText())
        // Stub echoes taskId back in the response body.
        assertEquals("my-task-42", body.get("taskId").asText())
    }

    @Test
    fun `POST task-id colon cancel parses force=true from request body`() = runTest {
        val url = "http://localhost:$serverPort/driver/v1/tasks/task-force:cancel"
        val response = client.post(url) {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(mapOf("force" to true)))
        }
        // Stub returns cancelled=true regardless of force; what we assert is the route + body parsing succeeded.
        assertEquals(HttpStatusCode.OK, response.status)
        val body = mapper.readTree(response.bodyAsText())
        assertEquals(true, body.get("cancelled").asBoolean())
    }

    @Test
    fun `POST task-id colon cancel returns cancelled=true from stub`() = runTest {
        val response = postCancel("any-id", force = false)
        assertEquals(HttpStatusCode.OK, response.status)
        val body = mapper.readTree(response.bodyAsText())
        assertEquals(true, body.get("cancelled").asBoolean())
    }

    @Test
    fun `creating task with valid runtimeVersion returns 200`() = runTest {
        val response = postTask(validTask(runtimeVersion = "2.*"))
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `creating task with malformed runtimeVersion is rejected with 400`() = runTest {
        // Security fix: "garbage" is not a valid VersionRange spec; driver must reject it.
        val response = postTask(validTask(runtimeVersion = "garbage"))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `creating task with double-dot runtimeVersion is rejected with 400`() = runTest {
        // "2..1" is another malformed spec that must not reach the workflow layer.
        val response = postTask(validTask(runtimeVersion = "2..1"))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // --- lifecycle additions: nullable iterationCount, client task ids, idle deadline ---

    @Test
    fun `interactive task with null iterationCount (unbounded) is accepted`() = runTest {
        val response = postTask(validTask(iterationCount = null, interactive = true))
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `non-interactive task with null iterationCount is rejected with 400`() = runTest {
        val response = postTask(validTask(iterationCount = null, interactive = false))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `task with a valid client-generated taskId is accepted`() = runTest {
        val response = postTask(validTask(taskId = "task-abc_123.def"))
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `task with an invalid client-generated taskId is rejected with 400`() = runTest {
        val response = postTask(validTask(taskId = "bad id/with spaces"))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `task with a non-positive idleDeadline is rejected with 400`() = runTest {
        val response = postTask(validTask(interactive = true, idleDeadlineSeconds = 0))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `task with a non-positive roundRetention is rejected with 400`() = runTest {
        val response = postTask(validTask(roundRetentionDays = -1))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // --- round submission / query status-code mapping ---

    @Test
    fun `a round the workflow rejects maps to 409 with the reason code`() = runTest {
        val response = postRound("reject-round", iteration = 2)
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertEquals("ROUND_IN_PROGRESS", mapper.readTree(response.bodyAsText()).get("code").asText())
    }

    @Test
    fun `an accepted round returns 202`() = runTest {
        val response = postRound("ok-task", iteration = 1)
        assertEquals(HttpStatusCode.Accepted, response.status)
    }

    @Test
    fun `an expired round result returns 410`() = runTest {
        val response = getRound("expired-round", iteration = 1)
        assertEquals(HttpStatusCode.Gone, response.status)
        assertEquals("ROUND_RESULT_EXPIRED", mapper.readTree(response.bodyAsText()).get("code").asText())
    }

    @Test
    fun `a ready round returns 200`() = runTest {
        val response = getRound("ok-task", iteration = 1)
        assertEquals(HttpStatusCode.OK, response.status)
    }
}
