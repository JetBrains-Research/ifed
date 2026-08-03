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
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.assigner.api.http.AgentTaskRequest
import org.jetbrains.ifed.assigner.api.http.DatasetDescriptor
import org.jetbrains.ifed.assigner.api.http.FleetSnapshot
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.time.Duration

// Integration coverage of dataset-descriptor propagation: task:request → registry → aggregator → fleet:browse (single-replica).
@Testcontainers
@Tag("docker")
class DatasetBrowseRegistryTest {

    companion object {
        private val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

        @JvmStatic
        @Container
        val temporal: TemporalServer = TemporalServer(rootDir)

        @JvmStatic
        @Container
        val gcs = StorageEmulator("test-project", "test-bucket-dataset-browse", rootDir)

        // Fixed opaque version token — the descriptor version is agent-controlled and opaque to the assigner.
        private const val V1 = "aabbccdd11223344"
        private const val V2 = "99887766aabbccdd"

        private val METRICS_SCHEMA = mapOf("loss" to "float32", "accuracy" to "float32")
        private val COUNTS_SCHEMA = mapOf("count" to "int32")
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

    private suspend fun readSnap(response: HttpResponse): FleetSnapshot =
        mapper.readValue(response.bodyAsText(), FleetSnapshot::class.java)

    // ---- byDataset populated -----------------------------------------------

    @Test
    fun `agent with dataset descriptor surfaces byDataset key in browse snapshot`() = runBlocking {
        val descriptor = DatasetDescriptor(
            name = "Metrics",
            version = V1,
            fields = METRICS_SCHEMA,
        )
        val poll = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/dataset",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(descriptor),
                    )
                )
            }
        }
        try {
            var snap: FleetSnapshot? = null
            withTimeout(10_000) {
                while (true) {
                    val response = browse("local" to "true")
                    snap = readSnap(response)
                    if ((snap?.byDataset?.containsKey("Metrics:$V1")) == true) break
                    delay(200)
                }
            }
            val result = requireNotNull(snap)
            assertEquals(1, result.byDataset["Metrics:$V1"])
            assertTrue(result.totalAvailable >= 1)
        } finally {
            poll.cancel()
        }
    }

    // ---- schemas absent without dataset filter -----------------------------

    @Test
    fun `schemas map is empty when dataset filter is absent`() = runBlocking {
        val descriptor = DatasetDescriptor(
            name = "Metrics",
            version = V1,
            fields = METRICS_SCHEMA,
        )
        val poll = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/nofilter",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(descriptor),
                    )
                )
            }
        }
        try {
            var snap: FleetSnapshot? = null
            withTimeout(10_000) {
                while (true) {
                    val response = browse("local" to "true")
                    snap = readSnap(response)
                    if ((snap?.byDataset?.containsKey("Metrics:$V1")) == true) break
                    delay(200)
                }
            }
            val result = requireNotNull(snap)
            // schemas must be empty when no dataset filter was given
            assertTrue(result.schemas.isEmpty()) {
                "Expected empty schemas without dataset filter, got: ${result.schemas}"
            }
        } finally {
            poll.cancel()
        }
    }

    // ---- schemas populated with dataset filter -----------------------------

    @Test
    fun `schemas map contains field types when dataset filter matches agent descriptor`() = runBlocking {
        val descriptor = DatasetDescriptor(
            name = "Metrics",
            version = V1,
            fields = METRICS_SCHEMA,
        )
        val poll = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/describe",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(descriptor),
                    )
                )
            }
        }
        try {
            var snap: FleetSnapshot? = null
            withTimeout(10_000) {
                while (true) {
                    val response = browse("local" to "true", "dataset" to "Metrics")
                    snap = readSnap(response)
                    if ((snap?.schemas?.containsKey("Metrics:$V1")) == true) break
                    delay(200)
                }
            }
            val result = requireNotNull(snap)
            val schema = result.schemas["Metrics:$V1"]
            assertEquals(mapOf("loss" to "float32", "accuracy" to "float32"), schema)
        } finally {
            poll.cancel()
        }
    }

    // ---- version-pinned describe filter ------------------------------------

    @Test
    fun `dataset filter with exact version pin populates schemas only for that version`() = runBlocking {
        val descriptorV1 = DatasetDescriptor(name = "Counts", version = V1, fields = COUNTS_SCHEMA)
        val descriptorV2 = DatasetDescriptor(
            name = "Counts",
            version = V2,
            fields = mapOf("total" to "int64"),
        )
        val poll1 = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/version-pin/a",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(descriptorV1),
                    )
                )
            }
        }
        val poll2 = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/version-pin/b",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(descriptorV2),
                    )
                )
            }
        }
        try {
            // wait until both agents are visible
            withTimeout(12_000) {
                while (true) {
                    val snap = readSnap(browse("local" to "true"))
                    if (snap.totalAvailable >= 2) break
                    delay(200)
                }
            }
            val snap = readSnap(browse("local" to "true", "dataset" to "Counts:$V1"))
            // only the pinned version entry should appear in schemas
            assertTrue(snap.schemas.containsKey("Counts:$V1")) {
                "Expected Counts:$V1 in schemas"
            }
            assertFalse(snap.schemas.containsKey("Counts:$V2")) {
                "Expected Counts:$V2 absent when filter pins $V1"
            }
            assertEquals(COUNTS_SCHEMA, snap.schemas["Counts:$V1"])
        } finally {
            poll1.cancel()
            poll2.cancel()
        }
    }

    // ---- filter-excluded agents yield no byDataset entry -------------------

    @Test
    fun `population filter that excludes dataset-holding agent yields empty byDataset`() = runBlocking {
        val descriptor = DatasetDescriptor(name = "Metrics", version = V1, fields = METRICS_SCHEMA)
        val poll = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/filter-excludes",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(descriptor),
                    )
                )
            }
        }
        try {
            // wait for agent to park
            withTimeout(10_000) {
                while (true) {
                    val snap = readSnap(browse("local" to "true"))
                    if (snap.totalAvailable >= 1) break
                    delay(200)
                }
            }
            // filter on a different population — agent is excluded
            val snap = readSnap(browse("local" to "true", "population" to "/other/population"))
            assertTrue(snap.byDataset.isEmpty()) {
                "Expected empty byDataset for non-matching population filter"
            }
        } finally {
            poll.cancel()
        }
    }

    // ---- two agents, same dataset name, different versions → two keys ------

    @Test
    fun `two agents with same dataset name but different schema versions produce two distinct byDataset keys`() = runBlocking {
        val poll1 = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/two-versions/alpha",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(DatasetDescriptor("Counts", V1, COUNTS_SCHEMA)),
                    )
                )
            }
        }
        val poll2 = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/two-versions/beta",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(DatasetDescriptor("Counts", V2, mapOf("total" to "int64"))),
                    )
                )
            }
        }
        try {
            var snap: FleetSnapshot? = null
            withTimeout(12_000) {
                while (true) {
                    val response = browse("local" to "true")
                    snap = readSnap(response)
                    if ((snap?.totalAvailable ?: 0) >= 2) break
                    delay(200)
                }
            }
            val result = requireNotNull(snap)
            // both "name:version" keys must be present
            assertTrue(result.byDataset.containsKey("Counts:$V1")) {
                "Expected Counts:$V1 key in byDataset"
            }
            assertTrue(result.byDataset.containsKey("Counts:$V2")) {
                "Expected Counts:$V2 key in byDataset"
            }
            assertEquals(1, result.byDataset["Counts:$V1"])
            assertEquals(1, result.byDataset["Counts:$V2"])
        } finally {
            poll1.cancel()
            poll2.cancel()
        }
    }

    // ---- dataset selector narrows the parked-agent set ----------------------------

    @Test
    fun `dataset selector excludes parked agents that do not hold it`() = runBlocking {
        val holder = DatasetDescriptor(name = "Holder", version = V1, fields = COUNTS_SCHEMA)
        val other = DatasetDescriptor(name = "Other", version = V1, fields = COUNTS_SCHEMA)
        val poll1 = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/has-dataset/a",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(holder),
                    )
                )
            }
        }
        val poll2 = async {
            client.post("${baseUrl()}/assigner/v2/task:request") {
                contentType(ContentType.Application.Json)
                setBody(
                    AgentTaskRequest(
                        population = "/browse/has-dataset/b",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        capacity = 1,
                        datasets = listOf(other),
                    )
                )
            }
        }
        try {
            withTimeout(12_000) {
                while (true) {
                    if (readSnap(browse("local" to "true")).totalAvailable >= 2) break
                    delay(200)
                }
            }
            val snap = readSnap(browse("local" to "true", "dataset" to "Holder"))
            assertEquals(1, snap.totalAvailable) { "only the Holder-holding agent should match" }
            assertTrue(snap.byDataset.containsKey("Holder:$V1"))
            assertFalse(snap.byDataset.containsKey("Other:$V1")) {
                "the excluded agent's datasets must not leak into byDataset"
            }
        } finally {
            poll1.cancel()
            poll2.cancel()
        }
    }
}
