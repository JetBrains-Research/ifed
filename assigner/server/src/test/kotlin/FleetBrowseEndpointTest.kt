package org.jetbrains.ifed.assigner.service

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
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.durationModule
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

/**
 * Tests for the GET /assigner/v2/fleet:browse route: query-param validation and snapshot
 * serialization. The route is served by an embedded server backed by a stub [AssignerApi] that
 * returns a zero snapshot — no Temporal or GCS. The live route → registry → aggregator path is
 * covered separately by [FleetBrowseRegistryTest]. Validation (population/version/engine) lives in
 * the route handler, so it is exercised here regardless of the stub.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class FleetBrowseEndpointTest {

    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private var serverPort: Int = 0
    private lateinit var client: HttpClient

    private val emptySnapshot = FleetSnapshot(
        totalAvailable = 0,
        replicasReached = 1,
        replicasTotal = 1,
        byPopulation = emptyMap(),
        byVersion = emptyMap(),
        byEngine = emptyMap(),
        byRuntimeVersion = emptyMap(),
        byGpu = emptyMap(),
        byOs = emptyMap(),
        byDataset = emptyMap(),
        schemas = emptyMap(),
    )

    private val stubAssigner = object : AssignerApi {
        override suspend fun browse(filter: FleetFilter, local: Boolean): FleetSnapshot = emptySnapshot
        override suspend fun abort(batch: AgentAbortBatch) {}
        override suspend fun ingestLogs(batch: AgentLogBatch) {}
        override suspend fun assign(request: AgentTaskRequest): AgentAssignment = error("unused")
        override suspend fun propose(proposal: AgentProposal): AgentProposalDecision = error("unused")
        override suspend fun submit(result: AgentSubmission): Boolean = error("unused")
        override suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse =
            error("unused")
    }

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
                }
            }
            routing { assignerRoutes(stubAssigner) }
        }.start(wait = false)
        serverPort = runBlocking { server.engine.resolvedConnectors().first().port }
        client = HttpClient(CIO)
    }

    @AfterAll
    fun tearDown() {
        client.close()
        server.stop(gracePeriodMillis = 0, timeoutMillis = 0)
    }

    private fun baseUrl() = "http://localhost:$serverPort"

    private suspend fun browse(vararg params: Pair<String, String>): HttpResponse {
        val query = params.joinToString("&") { (k, v) -> "$k=$v" }
        return client.get("${baseUrl()}/assigner/v2/fleet:browse?$query")
    }

    // ---- empty-registry happy path -----------------------------------------

    @Test
    fun `empty registry returns zero snapshot with single replica`() = runTest {
        val response = browse("local" to "true")

        assertEquals(HttpStatusCode.OK, response.status)
        val snap = mapper.readValue(response.bodyAsText(), FleetSnapshot::class.java)
        assertEquals(0, snap.totalAvailable)
        // local=true → FleetBrowser.local(), always single-instance (no peers configured)
        assertEquals(1, snap.replicasReached)
        assertEquals(1, snap.replicasTotal)
        assertTrue(snap.byPopulation.isEmpty())
        assertTrue(snap.byVersion.isEmpty())
        assertTrue(snap.byEngine.isEmpty())
        assertTrue(snap.byGpu.isEmpty())
        assertTrue(snap.byOs.isEmpty())
    }

    // ---- valid filtered call -----------------------------------------------

    @Test
    fun `valid engine filter pytorch against empty registry returns 200 with zeros`() = runTest {
        val response = browse("local" to "true", "engine" to "pytorch")

        assertEquals(HttpStatusCode.OK, response.status)
        val snap = mapper.readValue(response.bodyAsText(), FleetSnapshot::class.java)
        assertEquals(0, snap.totalAvailable)
        assertEquals(1, snap.replicasReached)
        assertEquals(1, snap.replicasTotal)
    }

    // ---- dataset selector validation ---------------------------------------

    @Test
    fun `dataset selector is accepted with and without a version pin`() = runTest {
        assertEquals(HttpStatusCode.OK, browse("local" to "true", "dataset" to "Iris").status)
        assertEquals(HttpStatusCode.OK, browse("local" to "true", "dataset" to "Iris:v1").status)
    }

    @Test
    fun `dataset selector with no name returns 400`() = runTest {
        assertEquals(HttpStatusCode.BadRequest, browse("local" to "true", "dataset" to ":v1").status)
    }

    @Test
    fun `dataset selector with an empty version returns 400`() = runTest {
        assertEquals(HttpStatusCode.BadRequest, browse("local" to "true", "dataset" to "Iris:").status)
    }

    @Test
    fun `an over-long dataset selector returns 400`() = runTest {
        val tooLong = "D".repeat(MAX_DATASET_SELECTOR_LEN + 1)
        assertEquals(HttpStatusCode.BadRequest, browse("local" to "true", "dataset" to tooLong).status)
    }

    @Test
    fun `repeated dataset params are all accepted`() = runTest {
        assertEquals(
            HttpStatusCode.OK,
            browse("local" to "true", "dataset" to "Iris", "dataset" to "Labels:v1").status,
        )
    }

    @Test
    fun `one malformed selector among several returns 400`() = runTest {
        assertEquals(
            HttpStatusCode.BadRequest,
            browse("local" to "true", "dataset" to "Iris", "dataset" to ":v1").status,
        )
    }

    // ---- population validation: disallowed characters ----------------------

    @Test
    fun `population with space character returns 400`() = runTest {
        val response = browse("local" to "true", "population" to "bad pop")

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `population with asterisk returns 400`() = runTest {
        val response = browse("local" to "true", "population" to "bad*pop")

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // ---- version validation: malformed range -------------------------------

    @Test
    fun `non-numeric version returns 400`() = runTest {
        val response = browse("local" to "true", "version" to "abc")

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `inverted version range returns 400`() = runTest {
        val response = browse("local" to "true", "version" to "5..1")

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // ---- engine validation: unknown enum value -----------------------------

    @Test
    fun `unknown engine value returns 400`() = runTest {
        val response = browse("local" to "true", "engine" to "bogus")

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // ---- engineVersion param parsing ----------------------------------------

    @Test
    fun `valid engineVersion comma list returns 200`() = runTest {
        val response = browse("local" to "true", "engineVersion" to "9f3a1c,aabbcc")

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `empty engineVersion param is treated as unconstrained returning 200`() = runTest {
        val response = browse("local" to "true", "engineVersion" to "")

        assertEquals(HttpStatusCode.OK, response.status)
        val snap = mapper.readValue(response.bodyAsText(), FleetSnapshot::class.java)
        // stub always returns zero agents; main point is no 400 and no zero-count from empty set
        assertEquals(0, snap.totalAvailable)
    }

    @Test
    fun `engineVersion with only commas is treated as unconstrained returning 200`() = runTest {
        val response = browse("local" to "true", "engineVersion" to ",")

        assertEquals(HttpStatusCode.OK, response.status)
    }

    // ---- runtimeVersion param parsing --------------------------------------

    @Test
    fun `valid runtimeVersion wildcard patch returns 200`() = runTest {
        val response = browse("local" to "true", "runtimeVersion" to "2.*")

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `inverted runtimeVersion range returns 400`() = runTest {
        val response = browse("local" to "true", "runtimeVersion" to "5..1")

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `non-numeric runtimeVersion returns 400`() = runTest {
        val response = browse("local" to "true", "runtimeVersion" to "abc")

        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `valid runtimeVersion open-ended range returns 200`() = runTest {
        val response = browse("local" to "true", "runtimeVersion" to "2.0.0..")

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `snapshot response includes byRuntimeVersion field`() = runTest {
        val response = browse("local" to "true")

        assertEquals(HttpStatusCode.OK, response.status)
        val snap = mapper.readValue(response.bodyAsText(), FleetSnapshot::class.java)
        // Field must be present (empty map is fine for a zero-agent stub)
        assertTrue(snap.byRuntimeVersion.isEmpty())
    }
}
