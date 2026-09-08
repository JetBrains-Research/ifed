package org.jetbrains.ifed.assigner.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.time.Duration

/**
 * End-to-end coverage of the fleet:browse aggregation: an agent parked via task:request must
 * surface in the browse snapshot. Exercises the full route → core → registry → aggregator path,
 * so it needs the real Temporal-backed [AssignerService]. Route validation and empty-registry
 * serialization are covered without Docker by [FleetBrowseEndpointTest].
 */
@Testcontainers
@Tag("docker")
class FleetBrowseRegistryTest {

    companion object {
        private val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

        @JvmStatic
        @Container
        val temporal: TemporalServer = TemporalServer(rootDir)

        @JvmStatic
        @Container
        val gcs = StorageEmulator("test-project", "test-bucket-browse", rootDir)
    }

    lateinit var server: AssignerService
    lateinit var client: HttpClient

    val tlsContext by lazy {
        TlsContext(
            certPath = rootDir.resolve("temporal/certs/client.pem").toString(),
            keyPath = rootDir.resolve("temporal/certs/client.key").toString(),
            caPath = rootDir.resolve("temporal/certs/ca.cert").toString(),
            required = true
        )
    }

    private val mapper = jacksonObjectMapper()
        .registerKotlinModule()
        .registerModule(durationModule)
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

    @BeforeEach
    fun setUp() {
        val storageSpec = ArtifactStorageSpec.Gcs(
            projectId = gcs.projectId,
            endpoint = gcs.endpoint,
            bucketName = gcs.bucketName,
            prefix = "",
        )
        val ctx = AssignerContext(
            temporalEndpoint = temporal.endpoint,
            tls = tlsContext,
            coreContext = AssignerCoreContext(
                longPollTimeout = Duration.ofSeconds(10),
                pollerInterval = Duration.ofMillis(500),
                contributionSizeLimitMb = 100,
                accessTtl = Duration.ofMinutes(15),
            ),
            dependencies = DependencyConfig(storageSpec),
        )
        server = AssignerService(ctx)
        server.start()
        client = HttpClient(CIO) {
            install(ContentNegotiation) {
                jackson {
                    registerKotlinModule()
                    registerModule(durationModule)
                    configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                }
            }
        }
    }

    @AfterEach
    fun tearDown() {
        client.close()
        server.close()
    }

    private suspend fun baseUrl() = "http://localhost:${server.port()}"

    private suspend fun browse(vararg params: Pair<String, String>): HttpResponse {
        val query = params.joinToString("&") { (k, v) -> "$k=$v" }
        return client.get("${baseUrl()}/assigner/v2/fleet:browse?$query")
    }

    @Test
    fun `parked agent appears in snapshot by population and engine`() = runBlocking {
        // byEngine keys on the abi string verbatim, so the value itself is arbitrary.
        val abi = "3.0.0"
        val poll = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/test/pop",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(2, 1, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(pytorch = true, pytorchAbi = abi)),
                        capacity = 1,
                    )
                )
            }
        }
        try {
            var snap: FleetSnapshot? = null
            withTimeout(10_000) {
                while (true) {
                    val response = browse("local" to "true")
                    snap = mapper.readValue(response.bodyAsText(), FleetSnapshot::class.java)
                    if ((snap?.totalAvailable ?: 0) >= 1) break
                    delay(200)
                }
            }
            val result = requireNotNull(snap)
            assertTrue(result.totalAvailable >= 1)
            assertEquals(1, result.byPopulation["/test/pop"])
            assertEquals(1, result.byEngine["pytorch:$abi"])
            assertEquals(1, result.replicasReached)
            assertEquals(1, result.replicasTotal)
        } finally {
            poll.cancel()
        }
    }
}
