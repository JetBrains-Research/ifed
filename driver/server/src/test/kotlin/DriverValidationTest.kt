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

        override suspend fun getUploads(targets: List<String>): ArtifactUploadResponse =
            ArtifactUploadResponse(
                storage = ArtifactStorageSpec.Fs(rootDir = java.nio.file.Path.of("/tmp")),
                uploads = emptyMap(),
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

    private fun validTask(runtimeVersion: String? = null): FederatedTask = FederatedTask(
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
}
