package org.jetbrains.ifed.assigner.service

import org.jetbrains.ifed.engine.api.common.*
import org.jetbrains.ifed.engine.api.common.FailureReason
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import io.ktor.client.*
import io.ktor.client.engine.cio.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine
import io.ktor.server.routing.routing
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.jackson.jackson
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
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

/**
 * Tests for the POST /assigner/v2/task:abort route: validation, deserialization, and
 * gzip + plain-JSON content-encoding. The route is served by an embedded server backed by a
 * no-op [AssignerApi] — no Temporal or GCS. The real core swallows aborts to absent workflows,
 * so happy-path calls return 204 just as the no-op stub does here.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AbortEndpointTest {

    private lateinit var server: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>
    private var serverPort: Int = 0
    private lateinit var client: HttpClient

    private val submissions = java.util.concurrent.CopyOnWriteArrayList<AgentSubmission>()

    private val stubAssigner = object : AssignerApi {
        override suspend fun abort(batch: AgentAbortBatch) {}
        override suspend fun ingestLogs(batch: AgentLogBatch) {}
        override suspend fun assign(request: AgentTaskRequest): AgentAssignment = error("unused")
        override suspend fun propose(proposal: AgentProposal): AgentProposalDecision = error("unused")
        override suspend fun submit(result: AgentSubmission): Boolean { submissions.add(result); return true }
        override suspend fun resolveDependencies(request: DependencyResolveRequest): DependencyResolveResponse =
            error("unused")

        override suspend fun browse(filter: FleetFilter, local: Boolean): FleetSnapshot = error("unused")
    }

    @BeforeAll
    fun setUp() {
        server = embeddedServer(Netty, port = 0) {
            install(ContentNegotiation) { jackson { registerKotlinModule() } }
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

    @Test
    fun `submission accepts bounded warnings and rejects invalid fields`() = runTest {
        val warning = ExecutionWarning(WarningReason.MPS_PRECISION_REDUCED, ExecutionStage.TRAINING,
            DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, "features"))
        suspend fun submit(warnings: List<ExecutionWarning>): HttpStatusCode = client.post("${baseUrl()}/assigner/v2/task:submit") {
            contentType(ContentType.Application.Json)
            setBody(mapper.writeValueAsString(AgentSubmission("agent", "iteration", "checksum", warnings)))
        }.status
        assertEquals(HttpStatusCode.OK, submit(listOf(warning)))
        val accepted = submissions.size
        assertEquals(listOf(warning), submissions.last().warnings)
        assertEquals(HttpStatusCode.BadRequest, submit(List(65) { warning }))
        assertEquals(HttpStatusCode.BadRequest, submit(listOf(warning.copy(
            field = DiagnosticField(DiagnosticSubject.SOURCE_OUTPUT, null, "private value /path")))))
        assertEquals(accepted, submissions.size)
    }

    // ---- helpers -----------------------------------------------------------

    private fun baseUrl() = "http://localhost:$serverPort"

    private val mapper = jacksonObjectMapper().registerKotlinModule().registerModule(durationModule)

    private fun gzip(data: ByteArray): ByteArray {
        val bos = ByteArrayOutputStream()
        GZIPOutputStream(bos).use { it.write(data) }
        return bos.toByteArray()
    }

    private fun makeReport(
        agentId: String = "agent-01",
        taskId: String = "task-abc",
        iterationId: String = "iter-01",
        iterationNumber: Long = 0L,
        population: String = "test/pop",
        phase: ErrorPhase = ErrorPhase.FEDERATE,
        category: ErrorCategory = ErrorCategory.NETWORK,
        timestamp: Long = System.currentTimeMillis(),
    ) = AgentAbort(
        agentId = agentId,
        taskId = taskId,
        iterationId = iterationId,
        iterationNumber = iterationNumber,
        population = population,
        phase = phase,
        category = category,
        timestamp = timestamp,
        reason = FailureReason.UNKNOWN,
        stage = ExecutionStage.UNKNOWN,
      context = null,
    )

    private suspend fun postGzipBatch(batch: AgentAbortBatch): HttpResponse {
        val json = mapper.writeValueAsBytes(batch)
        val compressed = gzip(json)
        return client.post("${baseUrl()}/assigner/v2/task:abort") {
            header(HttpHeaders.ContentEncoding, "gzip")
            contentType(ContentType.Application.Json)
            setBody(compressed)
        }
    }

    private suspend fun postRawJsonBatch(batch: AgentAbortBatch): HttpResponse {
        val json = mapper.writeValueAsBytes(batch)
        return client.post("${baseUrl()}/assigner/v2/task:abort") {
            contentType(ContentType.Application.Json)
            setBody(json)
        }
    }

    @Test
    fun `transfer diagnostic with observed retries is accepted`() = runTest {
        val report = makeReport(phase = ErrorPhase.DOWNLOAD, category = ErrorCategory.NETWORK).copy(
            reason = FailureReason.ARTIFACT_STORAGE_UNAVAILABLE,
            stage = ExecutionStage.INPUT_STATE_DOWNLOAD,
            context = FailureContext(null, emptyList(), true),
        )
        assertEquals(HttpStatusCode.NoContent, postRawJsonBatch(AgentAbortBatch(listOf(report))).status)
    }

    @Test
    fun `accepts public context and rejects unsafe or unknown context fields`() = runTest {
        val context = FailureContext(SourceLocation("plan.py", "source", 12), listOf(FieldObservation(
            DiagnosticField(DiagnosticSubject.DATASET_FIELD, "Iris", "features"),
            TensorDescription(DiagnosticType.FLOAT32, listOf(4)), TensorDescription(DiagnosticType.INT64, listOf(3)))))
        assertEquals(HttpStatusCode.NoContent, postRawJsonBatch(AgentAbortBatch(listOf(makeReport().copy(context = context)))).status)
        val base = mapper.valueToTree<com.fasterxml.jackson.databind.node.ObjectNode>(makeReport().copy(context = context))
        val variants = listOf(
            base.deepCopy().also { (it.path("context").path("location") as com.fasterxml.jackson.databind.node.ObjectNode).put("file", "/private/SECRET") },
            base.deepCopy().also { (it.path("context") as com.fasterxml.jackson.databind.node.ObjectNode).put("message", "SECRET") },
            base.deepCopy().also { (it.path("context").path("fields")[0].path("actual") as com.fasterxml.jackson.databind.node.ObjectNode).putArray("shape").add(-1) },
            base.deepCopy().also { (it.path("context").path("fields")[0].path("actual") as com.fasterxml.jackson.databind.node.ObjectNode).put("dtype", 1) },
        )
        for (variant in variants) {
            val response = client.post("${baseUrl()}/assigner/v2/task:abort") {
                contentType(ContentType.Application.Json)
                setBody("{\"entries\":[$variant]}")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(!response.bodyAsText().contains("SECRET"))
        }
    }

    @Test
    fun `rejects malformed diagnostics without echoing private values`() = runTest {
        val base = mapper.valueToTree<com.fasterxml.jackson.databind.node.ObjectNode>(makeReport())
        val variants = listOf(
            base.deepCopy().put("reason", "PRIVATE_SENTINEL"),
            base.deepCopy().put("stage", "PRIVATE_SENTINEL"),
            base.deepCopy().put("reason", 1),
            base.deepCopy().putNull("stage"),
            base.deepCopy().also { it.remove("reason") },
            base.deepCopy().put("description", "PRIVATE_SENTINEL"),
            base.deepCopy().put("reason", "SOURCE_ROW_COUNT_MISMATCH"),
        )
        for (variant in variants) {
            val response = client.post("${baseUrl()}/assigner/v2/task:abort") {
                contentType(ContentType.Application.Json)
                setBody("{\"entries\":[$variant]}")
            }
            assertEquals(HttpStatusCode.BadRequest, response.status)
            assertTrue(!response.bodyAsText().contains("PRIVATE_SENTINEL"))
        }
    }

    // ---- happy path --------------------------------------------------------

    /**
     * A valid gzip-encoded [AgentAbortBatch] with one entry must return 204.
     */
    @Test
    fun `valid gzip batch returns 204`() = runTest {
        val batch = AgentAbortBatch(listOf(makeReport()))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * The endpoint must also accept plain (uncompressed) JSON per the implementation
     * that falls back when GZIPInputStream throws ZipException.
     */
    @Test
    fun `valid plain JSON batch returns 204`() = runTest {
        val batch = AgentAbortBatch(listOf(makeReport(agentId = "agent-plain")))
        val response = postRawJsonBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * An empty entries list is a valid batch and must be accepted (204).
     */
    @Test
    fun `empty batch returns 204`() = runTest {
        val batch = AgentAbortBatch(emptyList())
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * A batch with exactly 500 entries (the maximum allowed) must be accepted.
     */
    @Test
    fun `batch with exactly 500 entries is accepted`() = runTest {
        val entries = (1..500).map { i ->
            makeReport(agentId = "agent-$i")
        }
        val response = postGzipBatch(AgentAbortBatch(entries))
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * A report carrying all [ErrorPhase] variants must be accepted.
     */
    @Test
    fun `all error phases are accepted`() = runTest {
        val entries = ErrorPhase.entries.map { phase ->
            makeReport(agentId = "agent-${phase.name}", phase = phase)
        }
        val response = postGzipBatch(AgentAbortBatch(entries))
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    // ---- validation: too many entries -------------------------------------

    /**
     * A batch with 501 entries exceeds the 500-entry cap and must be rejected with 400.
     */
    @Test
    fun `batch with 501 entries returns 400`() = runTest {
        val entries = (1..501).map { i -> makeReport(agentId = "agent-$i") }
        val response = postGzipBatch(AgentAbortBatch(entries))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    /**
     * The 400 body for an over-sized batch must mention the limit (500).
     */
    @Test
    fun `400 body mentions entry limit for oversized batch`() = runTest {
        val entries = (1..501).map { i -> makeReport(agentId = "agent-$i") }
        val response = postGzipBatch(AgentAbortBatch(entries))
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("500", ignoreCase = true)) {
            "Expected error body to mention limit 500, got: $body"
        }
    }

    // ---- validation: oversized id fields -----------------------------------

    /**
     * An [agentId] of exactly 128 characters must be accepted.
     */
    @Test
    fun `agentId of exactly 128 chars is accepted`() = runTest {
        val batch = AgentAbortBatch(listOf(makeReport(agentId = "a".repeat(128))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * An [agentId] exceeding 128 characters must be rejected with 400.
     */
    @Test
    fun `agentId exceeding 128 chars returns 400`() = runTest {
        val batch = AgentAbortBatch(listOf(makeReport(agentId = "a".repeat(129))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    /**
     * A [taskId] exceeding 128 characters must be rejected with 400.
     */
    @Test
    fun `taskId exceeding 128 chars returns 400`() = runTest {
        val batch = AgentAbortBatch(listOf(makeReport(taskId = "t".repeat(129))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    /**
     * An [iterationId] exceeding 128 characters must be rejected with 400.
     */
    @Test
    fun `iterationId exceeding 128 chars returns 400`() = runTest {
        val batch = AgentAbortBatch(listOf(makeReport(iterationId = "i".repeat(129))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // ---- validation: malformed JSON ----------------------------------------

    /**
     * A request with a corrupted JSON body must return 400 (deserialization failure).
     */
    @Test
    fun `malformed JSON body returns 400 or 500`() = runTest {
        val garbage = "{ not valid json !!".toByteArray()
        val response = client.post("${baseUrl()}/assigner/v2/task:abort") {
            contentType(ContentType.Application.Json)
            setBody(garbage)
        }
        assertTrue(
            response.status == HttpStatusCode.BadRequest ||
                response.status == HttpStatusCode.InternalServerError
        ) {
            "Expected 400 or 500 for malformed JSON, got: ${response.status}"
        }
    }

    /**
     * An empty request body must return 400 or 500 (cannot deserialize empty bytes).
     */
    @Test
    fun `empty body returns 400 or 500`() = runTest {
        val response = client.post("${baseUrl()}/assigner/v2/task:abort") {
            contentType(ContentType.Application.Json)
            setBody(ByteArray(0))
        }
        assertTrue(
            response.status == HttpStatusCode.BadRequest ||
                response.status == HttpStatusCode.InternalServerError
        ) {
            "Expected 400 or 500 for empty body, got: ${response.status}"
        }
    }
}
