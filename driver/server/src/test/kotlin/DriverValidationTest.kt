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
import org.jetbrains.ifed.driver.service.EngineRuntimeSource
import org.jetbrains.ifed.driver.service.driverRoutes
import org.jetbrains.ifed.engine.pytorch.common.PytorchRuntime
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.VersionRange
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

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

    // What the executor would report. Only pytorch declares anything, as in production:
    // an engine with no entry is unchecked, which is what makes the kotlin cases valid.
    private val stubRuntime = object : EngineRuntimeSource {
        override suspend fun of(engine: String) =
            if (engine == "pytorch") mapOf(
                PytorchRuntime.ABI to "1.0.0",
                PytorchRuntime.PYTHON to "3.13",
                PytorchRuntime.TORCH to "2.14",
            ) else emptyMap()
    }

    private val stubDriver = object : DriverApi {
        override suspend fun validateTask(task: FederatedTask) = Unit

        override suspend fun createTask(task: FederatedTask, idempotencyKey: String?): FederatedTaskStatus =
            FederatedTaskStatus(taskId = "stub", result = null, error = null)

        override suspend fun getTaskAttachment(taskId: String) = FederatedTaskAttachment(
            taskId, ComputationEngine(), 0L, ArtifactStorageSpec.Fs(java.nio.file.Path.of("/tmp")),
            "state.pt",
            ArtifactReference("https://storage.example/state.pt?signature=download", "state"),
            2L, 1L, null,
        )

        override suspend fun getTaskStatus(taskId: String): FederatedTaskStatus =
            FederatedTaskStatus(taskId = taskId, result = null, error = null)

        override suspend fun abortTask(taskId: String, force: Boolean): FederatedTaskStatus =
            FederatedTaskStatus(taskId = taskId, result = null, error = null, cancelled = true)

        override suspend fun finishTask(taskId: String, afterIteration: Long): FederatedTaskStatus =
            FederatedTaskStatus(taskId = taskId, result = null, error = null)

        override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse =
            ArtifactUploadResponse(
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                uploads = emptyMap(),
            )

        override suspend fun createIteration(taskId: String, spec: FederatedIterationSpec): FederatedIterationStatus =
            FederatedIterationStatus(
                iterationNumber = spec.afterIteration + 1,
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                sourceChecksum = spec.sourceState.checksum,
            )

        override suspend fun listIterations(taskId: String, from: Long, limit: Int): List<FederatedIterationStatus> =
            emptyList()

        override suspend fun getIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus =
            FederatedIterationStatus(
                iterationNumber = iterationNumber,
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                sourceChecksum = "stub-source-checksum",
            )

        override suspend fun cancelIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus =
            FederatedIterationStatus(
                iterationNumber = iterationNumber,
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                sourceChecksum = "stub-source-checksum",
            )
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
            routing { driverRoutes(stubDriver, stubRuntime) }
        }.start(wait = false)
        serverPort = runBlocking { server.engine.resolvedConnectors().first().port }
        client = HttpClient(CIO)
    }

    @AfterAll
    fun tearDown() {
        client.close()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
    }

    private fun validTask(runtimeVersion: String? = "2.*"): FederatedTask = FederatedTask(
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
        iterationCount = 1,
    )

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
    fun `GPU backend requirements reject unknown and contradictory settings`() = runTest {
        val task = validTask()
        for ((backend, gpu, status) in listOf(
            Triple("cuda", true, HttpStatusCode.OK),
            Triple("mps", null, HttpStatusCode.OK),
            Triple("metal", true, HttpStatusCode.BadRequest),
            Triple("cuda", false, HttpStatusCode.BadRequest),
        )) {
            val policy = task.computation.policy.copy(require = task.computation.policy.require.copy(gpuDevice = backend, gpu = gpu))
            val response = postTask(task.copy(computation = task.computation.copy(policy = policy)))
            assertEquals(status, response.status)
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
    fun `creating task without runtimeVersion is rejected with 400`() = runTest {
        // Every agent has a runtime version, so every task states which ones it accepts.
        val response = postTask(validTask(runtimeVersion = null))
        assertEquals(HttpStatusCode.BadRequest, response.status)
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

    @ParameterizedTest
    @ValueSource(strings = ["v2.*", "2x.*", "2.bad.*", "2147483648.*", "2.*.3", "v2.*..3.*", "..v2.*"])
    fun `creating task with mistyped wildcard runtimeVersion returns a useful 400`(spec: String) = runTest {
        val response = postTask(validTask(runtimeVersion = spec))
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("policy.require.runtime-version"))
        assertTrue(body.contains("Invalid wildcard version format"))
    }

    @Test
    fun `creating task with double-dot runtimeVersion is rejected with 400`() = runTest {
        // "2..1" is another malformed spec that must not reach the workflow layer.
        val response = postTask(validTask(runtimeVersion = "2..1"))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // --- iterationCount validation ---

    @Test
    fun `POST task with iterationCount 0 is accepted`() = runTest {
        val task = validTask().copy(iterationCount = 0L)
        val response = postTask(task)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `POST task with iterationCount minus 1 is rejected with 400`() = runTest {
        val task = validTask().copy(iterationCount = -1L)
        val response = postTask(task)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `POST task with iterationCount 0 and saved sourceState is accepted`() = runTest {
        val task = validTask().copy(
            iterationCount = 0L,
            computation = validTask().computation.copy(sourceState = ArtifactReference("state.pb", "chk")),
        )
        val response = postTask(task)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `POST task with iterationCount 2 and non-null sourceState is accepted`() = runTest {
        val task = validTask().copy(
            iterationCount = 2L,
            computation = validTask().computation.copy(sourceState = ArtifactReference("state.pb", "chk")),
        )
        val response = postTask(task)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    // --- iteration-create validation ---

    private fun validIterationSpec() = FederatedIterationSpec(
        afterIteration = 0L,
        sourceState = ArtifactReference(path = "valid/path.pb", checksum = "abc123"),
    )

    private suspend fun postIteration(taskId: String, spec: FederatedIterationSpec): HttpResponse {
        val url = "http://localhost:$serverPort/driver/v1/tasks/$taskId/iterations"
        return client.post(url) {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(spec))
        }
    }

    // Spins up a one-shot Netty server with the standard Jackson config, runs the block, then stops it.
    private suspend fun withDriver(driver: DriverApi, block: suspend (baseUrl: String) -> Unit) {
        val s = embeddedServer(Netty, port = 0) {
            install(ContentNegotiation) {
                jackson {
                    registerKotlinModule()
                    registerModule(durationModule)
                    configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                }
            }
            routing { driverRoutes(driver, stubRuntime) }
        }.start(wait = false)
        val port = runBlocking { s.engine.resolvedConnectors().first().port }
        try {
            block("http://localhost:$port")
        } finally {
            s.stop(gracePeriodMillis = 0, timeoutMillis = 0)
        }
    }

    @Test
    fun `iteration afterIteration minus 1 is rejected with 400`() = runTest {
        val spec = validIterationSpec().copy(afterIteration = -1L)
        val response = postIteration("task-1", spec)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `iteration empty sourceState path is rejected with 400`() = runTest {
        val spec = validIterationSpec().copy(sourceState = ArtifactReference(path = "", checksum = "chk"))
        val response = postIteration("task-1", spec)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `iteration sourceState path containing dot-dot is rejected with 400`() = runTest {
        val spec = validIterationSpec().copy(sourceState = ArtifactReference(path = "../evil/path", checksum = "chk"))
        val response = postIteration("task-1", spec)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `iteration sourceState path starting with slash is rejected with 400`() = runTest {
        val spec = validIterationSpec().copy(sourceState = ArtifactReference(path = "/absolute/path", checksum = "chk"))
        val response = postIteration("task-1", spec)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `iteration empty sourceState checksum is rejected with 400`() = runTest {
        val spec = validIterationSpec().copy(sourceState = ArtifactReference(path = "valid/path.pb", checksum = ""))
        val response = postIteration("task-1", spec)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `iteration cardinality 0 is rejected with 400`() = runTest {
        val spec = validIterationSpec().copy(cardinality = 0)
        val response = postIteration("task-1", spec)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `iteration with all optionals omitted is accepted`() = runTest {
        val spec = FederatedIterationSpec(
            afterIteration = 0L,
            sourceState = ArtifactReference(path = "valid/path.pb", checksum = "abc123"),
        )
        val response = postIteration("task-1", spec)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `iteration cardinality 1 is accepted`() = runTest {
        val spec = validIterationSpec().copy(cardinality = 1)
        val response = postIteration("task-1", spec)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    // --- Idempotency-Key header → createTask ---

    @Test
    fun `the Idempotency-Key header reaches createTask`() = runTest {
        val seen = mutableListOf<String?>()
        val recordingDriver = object : DriverApi by stubDriver {
            override suspend fun createTask(task: FederatedTask, idempotencyKey: String?): FederatedTaskStatus {
                seen.add(idempotencyKey)
                return FederatedTaskStatus(taskId = "stub", result = null, error = null)
            }
        }
        withDriver(recordingDriver) { baseUrl ->
            for (header in listOf("key-1", "  key-2  ", "   ")) {
                val response = client.post("$baseUrl/driver/v1/tasks") {
                    contentType(ContentType.Application.Json)
                    header(IDEMPOTENCY_KEY_HEADER, header)
                    setBody(mapper.writeValueAsBytes(validTask()))
                }
                assertEquals(HttpStatusCode.OK, response.status)
            }
            val response = client.post("$baseUrl/driver/v1/tasks") {
                contentType(ContentType.Application.Json)
                setBody(mapper.writeValueAsBytes(validTask()))
            }
            assertEquals(HttpStatusCode.OK, response.status)
        }
        assertEquals(listOf("key-1", "key-2", null, null), seen, "a blank or absent header must read as no key")
    }

    // --- IterationConflictException → 409 ---

    @Test
    fun `IterationConflictException from driver stub maps to 409`() = runTest {
        val conflictDriver = object : DriverApi by stubDriver {
            override suspend fun createIteration(taskId: String, spec: FederatedIterationSpec): FederatedIterationStatus =
                throw IterationConflictException("race condition")
        }
        withDriver(conflictDriver) { baseUrl ->
            val response = client.post("$baseUrl/driver/v1/tasks/any/iterations") {
                contentType(ContentType.Application.Json)
                setBody(mapper.writeValueAsBytes(validIterationSpec()))
            }
            assertEquals(HttpStatusCode.Conflict, response.status)
        }
    }

    @Test
    fun `WorkflowNotFoundException from driver stub maps to 404 on iteration create`() = runTest {
        val notFoundDriver = object : DriverApi by stubDriver {
            override suspend fun createIteration(taskId: String, spec: FederatedIterationSpec): FederatedIterationStatus {
                throw io.temporal.client.WorkflowNotFoundException(
                    io.temporal.api.common.v1.WorkflowExecution.newBuilder().setWorkflowId(taskId).build(),
                    "FederatedTaskWorkflow",
                    RuntimeException("not found"),
                )
            }
        }
        withDriver(notFoundDriver) { baseUrl ->
            val response = client.post("$baseUrl/driver/v1/tasks/missing-task/iterations") {
                contentType(ContentType.Application.Json)
                setBody(mapper.writeValueAsBytes(validIterationSpec()))
            }
            assertEquals(HttpStatusCode.NotFound, response.status)
        }
    }

    @Test
    fun `successful iteration create returns 200 with Location header`() = runTest {
        val spec = validIterationSpec()
        val response = postIteration("my-task", spec)
        assertEquals(HttpStatusCode.OK, response.status)
        val location = response.headers[HttpHeaders.Location]
        assertTrue(location != null && location.contains("/driver/v1/tasks/my-task/iterations/")) {
            "Location header must point at the iteration; got: $location"
        }
    }

    // --- GET .../iterations query-param validation ---

    private suspend fun getIterations(taskId: String, params: String = ""): HttpResponse {
        val url = "http://localhost:$serverPort/driver/v1/tasks/$taskId/iterations$params"
        return client.get(url)
    }

    @Test
    fun `GET iterations from 0 is rejected with 400`() = runTest {
        val response = getIterations("task-1", "?from=0")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `GET iterations limit 0 is rejected with 400`() = runTest {
        val response = getIterations("task-1", "?limit=0")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `GET iterations limit 1001 is rejected with 400`() = runTest {
        val response = getIterations("task-1", "?limit=1001")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `GET iterations with no params uses defaults and returns 200`() = runTest {
        val response = getIterations("task-1")
        assertEquals(HttpStatusCode.OK, response.status)
    }

    // --- GET .../iterations/{n} validation ---

    private suspend fun getIteration(taskId: String, n: String): HttpResponse {
        val url = "http://localhost:$serverPort/driver/v1/tasks/$taskId/iterations/$n"
        return client.get(url)
    }

    @Test
    fun `GET iteration with n 0 is rejected with 400`() = runTest {
        val response = getIteration("task-1", "0")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `GET iteration with non-numeric segment is rejected with 400`() = runTest {
        val response = getIteration("task-1", "abc")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `GET iteration WorkflowNotFoundException maps to 404`() = runTest {
        val notFoundDriver = object : DriverApi by stubDriver {
            override suspend fun getIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus {
                throw io.temporal.client.WorkflowNotFoundException(
                    io.temporal.api.common.v1.WorkflowExecution.newBuilder().setWorkflowId(taskId).build(),
                    "FederatedTaskWorkflow",
                    RuntimeException("not found"),
                )
            }
        }
        withDriver(notFoundDriver) { baseUrl ->
            val response = client.get("$baseUrl/driver/v1/tasks/task-1/iterations/1")
            assertEquals(HttpStatusCode.NotFound, response.status)
        }
    }

    // --- POST .../iterations/{n}:cancel validation ---

    private suspend fun postCancelIteration(taskId: String, iteration: String): HttpResponse {
        val url = "http://localhost:$serverPort/driver/v1/tasks/$taskId/iterations/$iteration:cancel"
        return client.post(url)
    }

    @Test
    fun `cancel iteration with n 0 is rejected with 400`() = runTest {
        val response = postCancelIteration("task-1", "0")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `cancel iteration with non-numeric segment is rejected with 400`() = runTest {
        val response = postCancelIteration("task-1", "abc")
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `cancel iteration WorkflowNotFoundException maps to 404`() = runTest {
        val notFoundDriver = object : DriverApi by stubDriver {
            override suspend fun cancelIteration(taskId: String, iterationNumber: Long): FederatedIterationStatus {
                throw io.temporal.client.WorkflowNotFoundException(
                    io.temporal.api.common.v1.WorkflowExecution.newBuilder().setWorkflowId(taskId).build(),
                    "FederatedTaskWorkflow",
                    RuntimeException("not found"),
                )
            }
        }
        withDriver(notFoundDriver) { baseUrl ->
            val response = client.post("$baseUrl/driver/v1/tasks/task-1/iterations/1:cancel")
            assertEquals(HttpStatusCode.NotFound, response.status)
        }
    }

    @Test
    fun `cancel iteration success returns stub status`() = runTest {
        val response = postCancelIteration("task-1", "5")
        assertEquals(HttpStatusCode.OK, response.status)
        val body = mapper.readTree(response.bodyAsText())
        assertEquals(5L, body.get("iterationNumber").asLong()) { "stub echoes back iterationNumber 5" }
    }

    @Test
    fun `attachment route returns the driver snapshot`() = runTest {
        withDriver(stubDriver) { baseUrl ->
            val client = org.jetbrains.ifed.driver.client.DriverClient(baseUrl)
            val attached = client.getTaskAttachment("session-id")
            assertEquals("session-id", attached.taskId)
            assertEquals("state.pt", attached.currentStatePath)
            assertEquals("https://storage.example/state.pt?signature=download", attached.currentState?.path)
            assertEquals("state", attached.currentState?.checksum)
            assertEquals(2L, attached.requestedIteration)
            assertEquals(1L, attached.completedIteration)
        }
    }

    @Test
    fun `finish route passes the expected iteration to the driver`() = runTest {
        var finished: Pair<String, Long>? = null
        val recordingDriver = object : DriverApi by stubDriver {
            override suspend fun finishTask(taskId: String, afterIteration: Long): FederatedTaskStatus {
                finished = taskId to afterIteration
                return FederatedTaskStatus(taskId, null, null)
            }
        }
        withDriver(recordingDriver) { baseUrl ->
            val driver = org.jetbrains.ifed.driver.client.DriverClient(baseUrl)
            assertEquals("session-id", driver.finishTask("session-id", 2L).taskId)
            assertEquals("session-id" to 2L, finished)
        }
    }

    @Test
    fun `finish route rejects invalid cursor and maps conflicts`() = runTest {
        val conflictDriver = object : DriverApi by stubDriver {
            override suspend fun finishTask(taskId: String, afterIteration: Long): FederatedTaskStatus =
                throw IterationConflictException("iteration running")
        }
        withDriver(conflictDriver) { baseUrl ->
            for ((after, expected) in listOf(0L to HttpStatusCode.BadRequest, 1L to HttpStatusCode.Conflict)) {
                val response = client.post("$baseUrl/driver/v1/tasks/session-id:finish") {
                    contentType(ContentType.Application.Json)
                    setBody(mapper.writeValueAsBytes(FinishRequest(after)))
                }
                assertEquals(expected, response.status)
            }
        }
    }

    @Test
    fun `finish route maps missing workflows to 404`() = runTest {
        val missingDriver = object : DriverApi by stubDriver {
            override suspend fun finishTask(taskId: String, afterIteration: Long): FederatedTaskStatus =
                throw io.temporal.client.WorkflowNotFoundException(
                    io.temporal.api.common.v1.WorkflowExecution.newBuilder().setWorkflowId(taskId).build(),
                    "FederatedTaskWorkflow", null,
                )
        }
        withDriver(missingDriver) { baseUrl ->
            val response = client.post("$baseUrl/driver/v1/tasks/missing:finish") {
                contentType(ContentType.Application.Json)
                setBody(mapper.writeValueAsBytes(FinishRequest(1L)))
            }
            assertEquals(HttpStatusCode.NotFound, response.status)
        }
    }
}
