import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.engine.*
import io.ktor.server.netty.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.routing.*
import io.ktor.serialization.jackson.*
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
import java.util.concurrent.atomic.AtomicReference

// Route-level integration tests for principal resolution in driverRoutes — no Temporal.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DriverPrincipalRoutingTest {

    // Captures the last principal passed to each op so we can assert the header → principal contract.
    private val capturedCreatePrincipal = AtomicReference<String?>()
    private val capturedGetPrincipal = AtomicReference<String?>()
    private val capturedUploadsPrincipal = AtomicReference<String?>()

    // The principal is the gateway-supplied email.
    private val principalEmail = "alice@example.com"

    private val capturingDriver = object : ScopedDriver {
        override suspend fun createTask(task: FederatedTask, principal: String): FederatedTaskStatus {
            capturedCreatePrincipal.set(principal)
            return FederatedTaskStatus(taskId = "cap", result = null, error = null)
        }

        override suspend fun getTaskStatus(taskId: String, principal: String): FederatedTaskStatus {
            capturedGetPrincipal.set(principal)
            return FederatedTaskStatus(taskId = taskId, result = null, error = null)
        }

        override suspend fun abortTask(taskId: String, force: Boolean, principal: String): FederatedTaskStatus =
            FederatedTaskStatus(taskId = taskId, result = null, error = null, cancelled = true)

        override suspend fun getUploads(targets: List<String>, principal: String): ArtifactUploadResponse {
            capturedUploadsPrincipal.set(principal)
            return ArtifactUploadResponse(
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                uploads = emptyMap(),
            )
        }
    }

    // Two embedded servers: one fail-closed (requirePrincipal=true), one flag-off (requirePrincipal=false).
    private lateinit var strictServer: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private lateinit var openServer: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private var strictPort: Int = 0
    private var openPort: Int = 0
    private lateinit var client: HttpClient

    private val mapper = jacksonObjectMapper()
        .registerKotlinModule()
        .registerModule(durationModule)
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    private fun makeServer(requirePrincipal: Boolean) =
        embeddedServer(Netty, port = 0) {
            install(ContentNegotiation) {
                jackson {
                    registerKotlinModule()
                    registerModule(durationModule)
                    configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                }
            }
            routing { driverRoutes(capturingDriver, requirePrincipal) }
        }.start(wait = false)

    @BeforeAll
    fun setUp() {
        strictServer = makeServer(requirePrincipal = true)
        openServer = makeServer(requirePrincipal = false)
        strictPort = runBlocking { strictServer.engine.resolvedConnectors().first().port }
        openPort = runBlocking { openServer.engine.resolvedConnectors().first().port }
        client = HttpClient(CIO)
    }

    @AfterAll
    fun tearDown() {
        client.close()
        strictServer.stop(gracePeriodMillis = 0, timeoutMillis = 0)
        openServer.stop(gracePeriodMillis = 0, timeoutMillis = 0)
    }

    // Artifacts must sit under the posting principal's own upload prefix to pass validation.
    private fun validTask(principal: String): FederatedTask = FederatedTask(
        population = Population(
            name = "test/pop",
            cardinality = 1,
            version = VersionRange.of("1.*"),
        ),
        computation = Computation(
            engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
            serverPlan = ArtifactReference(path = "${uploadPrefix(principal)}u1/plan.pb", checksum = "cs"),
            agentPlan = ArtifactReference(path = "${uploadPrefix(principal)}u1/plan.pb", checksum = "cs"),
            sourceState = null,
            policy = ComputationPolicy(
                dataAvailability = emptyList(),
                assignSeparation = AssignSeparationPolicy(iterationDelta = 0, separationGroupKey = null, separationBaseIndex = 0),
                require = Requirements(),
            ),
        ),
        iterationCount = 1,
    )

    private suspend fun postTask(port: Int, principal: String? = null): HttpResponse =
        client.post("http://localhost:$port/driver/v1/tasks") {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(validTask(principal ?: DEFAULT_PRINCIPAL)))
            if (principal != null) header("X-Auth-Request-Email", principal)
        }

    private suspend fun getTaskStatus(port: Int, taskId: String, principal: String? = null): HttpResponse =
        client.get("http://localhost:$port/driver/v1/tasks/$taskId") {
            if (principal != null) header("X-Auth-Request-Email", principal)
        }

    // --- fail-closed 401 cases ---

    @Test
    fun `requirePrincipal=true and no header returns 401 on POST tasks`() = runTest {
        val response = postTask(strictPort, principal = null)
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `requirePrincipal=true and blank header returns 401 on POST tasks`() = runTest {
        val response = client.post("http://localhost:$strictPort/driver/v1/tasks") {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(validTask(DEFAULT_PRINCIPAL)))
            header("X-Auth-Request-Email", "   ")
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `requirePrincipal=true and no header returns 401 on GET task status`() = runTest {
        val response = getTaskStatus(strictPort, "some-task", principal = null)
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    // --- header → principal routing cases ---

    @Test
    fun `requirePrincipal=true and header present routes createTask with that principal`() = runTest {
        capturedCreatePrincipal.set(null)
        val response = postTask(strictPort, principal = principalEmail)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(principalEmail, capturedCreatePrincipal.get())
    }

    @Test
    fun `requirePrincipal=true and header present routes getTaskStatus with that principal`() = runTest {
        capturedGetPrincipal.set(null)
        val response = getTaskStatus(strictPort, "task-99", principal = principalEmail)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(principalEmail, capturedGetPrincipal.get())
    }

    // --- flag-off DEFAULT_PRINCIPAL fallback ---

    @Test
    fun `requirePrincipal=false and no header routes createTask with DEFAULT_PRINCIPAL`() = runTest {
        capturedCreatePrincipal.set(null)
        val response = postTask(openPort, principal = null)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(DEFAULT_PRINCIPAL, capturedCreatePrincipal.get())
    }

    @Test
    fun `requirePrincipal=false and no header does not return 401`() = runTest {
        val response = postTask(openPort, principal = null)
        assertEquals(HttpStatusCode.OK, response.status)
    }

    // --- uploads is task-scoped too: it must resolve a principal, not bypass the gate ---

    @Test
    fun `requirePrincipal=true and no header returns 401 on GET uploads`() = runTest {
        val response = client.get("http://localhost:$strictPort/driver/v1/uploads?target=plan.pb")
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `requirePrincipal=true and header present routes getUploads with that principal`() = runTest {
        capturedUploadsPrincipal.set(null)
        val response = client.get("http://localhost:$strictPort/driver/v1/uploads?target=plan.pb") {
            header("X-Auth-Request-Email", principalEmail)
        }
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(principalEmail, capturedUploadsPrincipal.get())
    }

    // --- sentinel principal ("local") must never be claimable by a caller ---

    @Test
    fun `requirePrincipal=true and header is DEFAULT_PRINCIPAL returns 401 on POST tasks`() = runTest {
        val response = client.post("http://localhost:$strictPort/driver/v1/tasks") {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(validTask(DEFAULT_PRINCIPAL)))
            header("X-Auth-Request-Email", DEFAULT_PRINCIPAL)
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `requirePrincipal=false and header is DEFAULT_PRINCIPAL returns 401 on POST tasks`() = runTest {
        val response = client.post("http://localhost:$openPort/driver/v1/tasks") {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsBytes(validTask(DEFAULT_PRINCIPAL)))
            header("X-Auth-Request-Email", DEFAULT_PRINCIPAL)
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }

    @Test
    fun `requirePrincipal=false and no header returns 200 and uses DEFAULT_PRINCIPAL`() = runTest {
        capturedCreatePrincipal.set(null)
        val response = postTask(openPort, principal = null)
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals(DEFAULT_PRINCIPAL, capturedCreatePrincipal.get())
    }

    @Test
    fun `requirePrincipal=false and header is DEFAULT_PRINCIPAL returns 401 on GET task status`() = runTest {
        val response = client.get("http://localhost:$openPort/driver/v1/tasks/some-task") {
            header("X-Auth-Request-Email", DEFAULT_PRINCIPAL)
        }
        assertEquals(HttpStatusCode.Unauthorized, response.status)
    }
}
