package org.jetbrains.ifed.assigner.service

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.*
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.population.Version
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance

// Descriptor validation on POST /assigner/v2/task:request, served by an embedded server with a stub AssignerApi.
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class TaskRequestDescriptorValidationTest {

    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private var serverPort: Int = 0
    private lateinit var client: HttpClient

    private val stubAssigner = object : AssignerApi {
        override suspend fun assign(request: AgentTaskRequest): AgentAssignment =
            AgentAssignment(agentId = "stub", tasks = emptyList())

        override suspend fun ingestLogs(batch: AgentLogBatch) {}
        override suspend fun abort(batch: AgentAbortBatch) {}
        override suspend fun propose(proposal: AgentProposal): AgentProposalDecision = error("unused")
        override suspend fun submit(result: AgentSubmission): Boolean = error("unused")
        override suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse =
            error("unused")

        override suspend fun browse(filter: FleetFilter, local: Boolean): FleetSnapshot = error("unused")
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

    private suspend fun postRequest(descriptors: List<DatasetDescriptor>) =
        client.post("${baseUrl()}/assigner/v2/task:request") {
            contentType(ContentType.Application.Json)
            setBody(
                mapper.writeValueAsString(
                    AgentTaskRequest(
                        population = "/test/pop",
                        version = Version(1, 0, 0),
                        runtimeVersion = Version(1, 0, 0),
                        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
                        datasets = descriptors,
                    )
                )
            )
        }

    @Test
    fun `valid descriptors are accepted`() = runTest {
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", mapOf("x" to "float32"))))
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `empty descriptors are accepted`() = runTest {
        val response = postRequest(emptyList())
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `more than 64 descriptors returns 400`() = runTest {
        val descriptors = (1..65).map { DatasetDescriptor("Data$it", "aabbccdd11223344", emptyMap()) }
        assertEquals(HttpStatusCode.BadRequest, postRequest(descriptors).status)
    }

    @Test
    fun `non-PascalCase dataset name returns 400`() = runTest {
        val response = postRequest(listOf(DatasetDescriptor("not_pascal", "aabbccdd11223344", emptyMap())))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `internal double-underscore name passing SAFE_SEGMENT is accepted`() = runTest {
        val response = postRequest(listOf(DatasetDescriptor("__history__", "aabbccdd11223344", emptyMap())))
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `invalid version returns 400`() = runTest {
        val response = postRequest(listOf(DatasetDescriptor("Iris", "bad version!", emptyMap())))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `more than 5000 fields returns 400`() = runTest {
        val fields = (1..5001).associate { "f$it" to "float32" }
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", fields)))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `a wide descriptor within the 5000-field limit is accepted`() = runTest {
        val fields = (1..5000).associate { "f$it" to "float32" }
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", fields)))
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `a truncated descriptor with no fields is accepted`() = runTest {
        val descriptor = DatasetDescriptor("Iris", "aabbccdd11223344", emptyMap(), truncated = true)
        assertEquals(HttpStatusCode.OK, postRequest(listOf(descriptor)).status)
    }

    @Test
    fun `a truncated descriptor carrying fields returns 400`() = runTest {
        val descriptor = DatasetDescriptor("Iris", "aabbccdd11223344", mapOf("x" to "float32"), truncated = true)
        assertEquals(HttpStatusCode.BadRequest, postRequest(listOf(descriptor)).status)
    }

    @Test
    fun `field key longer than the text limit returns 400`() = runTest {
        val fields = mapOf("k".repeat(2049) to "float32")
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", fields)))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `a field key at the writer's 1024-char bound is accepted`() = runTest {
        // the agent may now write and report a name this long, so the server must not reject it
        val fields = mapOf("k".repeat(1024) to "float32")
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", fields)))
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `field value longer than the text limit returns 400`() = runTest {
        val fields = mapOf("x" to "v".repeat(2049))
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", fields)))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `field name with a dot is accepted (parquet columns may contain dots)`() = runTest {
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", mapOf("a.b.c" to "float32"))))
        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
    fun `field key with a control character returns 400`() = runTest {
        val fields = mapOf("x${Char(0x07)}y" to "float32")
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", fields)))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `field type value containing a paren returns 400`() = runTest {
        val fields = mapOf("feature" to "__import__('os').system")
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", fields)))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    @Test
    fun `field type value containing an equals sign returns 400`() = runTest {
        val fields = mapOf("feature" to "x=1")
        val response = postRequest(listOf(DatasetDescriptor("Iris", "aabbccdd11223344", fields)))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }
}
