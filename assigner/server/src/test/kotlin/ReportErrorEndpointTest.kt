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
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.assigner.api.http.AgentErrorReport
import org.jetbrains.ifed.assigner.api.http.AgentErrorReportBatch
import org.jetbrains.ifed.assigner.api.http.ErrorPhase
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.time.Duration
import java.util.zip.GZIPOutputStream

/**
 * Integration tests for the POST /assigner/v2/task:report-error endpoint.
 *
 * These tests exercise the HTTP route, validation logic, and deserialization (including
 * gzip + plain JSON content-encoding). The downstream [AssignerCore.reportErrors] is
 * invoked in-process; for happy-path calls the signal will be forwarded to a Temporal
 * workflow that does not exist, which [AssignerCore] swallows silently — so the HTTP
 * response is still 204 No Content.
 */
@Testcontainers
class ReportErrorEndpointTest {

    val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

    @Container
    val temporal: TemporalServer = TemporalServer(rootDir)

    @Container
    val gcs = StorageEmulator("test-project", "test-bucket-err", rootDir)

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

    // ---- helpers -----------------------------------------------------------

    private suspend fun baseUrl() = "http://localhost:${server.port()}"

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
        message: String = "connection refused",
        timestamp: Long = System.currentTimeMillis(),
    ) = AgentErrorReport(
        agentId = agentId,
        taskId = taskId,
        iterationId = iterationId,
        iterationNumber = iterationNumber,
        population = population,
        phase = phase,
        message = message,
        timestamp = timestamp,
    )

    private suspend fun postGzipBatch(batch: AgentErrorReportBatch): HttpResponse {
        val json = mapper.writeValueAsBytes(batch)
        val compressed = gzip(json)
        return client.post("${baseUrl()}/assigner/v2/task:report-error") {
            header(HttpHeaders.ContentEncoding, "gzip")
            contentType(ContentType.Application.Json)
            setBody(compressed)
        }
    }

    private suspend fun postRawJsonBatch(batch: AgentErrorReportBatch): HttpResponse {
        val json = mapper.writeValueAsBytes(batch)
        return client.post("${baseUrl()}/assigner/v2/task:report-error") {
            contentType(ContentType.Application.Json)
            setBody(json)
        }
    }

    // ---- happy path --------------------------------------------------------

    /**
     * A valid gzip-encoded [AgentErrorReportBatch] with one entry must return 204.
     * [AssignerCore.reportErrors] will attempt to signal a non-existent Temporal
     * workflow, which it swallows — the HTTP response must still be 204.
     */
    @Test
    fun `valid gzip batch returns 204`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport()))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * The endpoint must also accept plain (uncompressed) JSON per the implementation
     * that falls back when GZIPInputStream throws ZipException.
     */
    @Test
    fun `valid plain JSON batch returns 204`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport(agentId = "agent-plain")))
        val response = postRawJsonBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * An empty entries list is a valid batch and must be accepted (204).
     * [AssignerCore.reportErrors] short-circuits on empty input, so no Temporal call
     * is made.
     */
    @Test
    fun `empty batch returns 204`() = runTest {
        val batch = AgentErrorReportBatch(emptyList())
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * A batch with exactly 500 entries (the maximum allowed) must be accepted.
     */
    @Test
    fun `batch with exactly 500 entries is accepted`() = runTest {
        val entries = (1..500).map { i ->
            makeReport(agentId = "agent-$i", message = "error $i")
        }
        val response = postGzipBatch(AgentErrorReportBatch(entries))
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
        val response = postGzipBatch(AgentErrorReportBatch(entries))
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    // ---- validation: too many entries -------------------------------------

    /**
     * A batch with 501 entries exceeds the 500-entry cap and must be rejected with 400.
     */
    @Test
    fun `batch with 501 entries returns 400`() = runTest {
        val entries = (1..501).map { i -> makeReport(agentId = "agent-$i") }
        val response = postGzipBatch(AgentErrorReportBatch(entries))
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    /**
     * The 400 body for an over-sized batch must mention the limit (500).
     */
    @Test
    fun `400 body mentions entry limit for oversized batch`() = runTest {
        val entries = (1..501).map { i -> makeReport(agentId = "agent-$i") }
        val response = postGzipBatch(AgentErrorReportBatch(entries))
        assertEquals(HttpStatusCode.BadRequest, response.status)
        val body = response.bodyAsText()
        assertTrue(body.contains("500", ignoreCase = true)) {
            "Expected error body to mention limit 500, got: $body"
        }
    }

    // ---- validation: oversized message ------------------------------------

    /**
     * A message with exactly 200 characters (the boundary) must be accepted.
     */
    @Test
    fun `message of exactly 200 chars is accepted`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport(message = "m".repeat(200))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * A message exceeding 200 characters must be rejected with 400.
     */
    @Test
    fun `message exceeding 200 chars returns 400`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport(message = "x".repeat(201))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    /**
     * The 400 body for an oversized message must mention the limit (200).
     */
    @Test
    fun `400 body mentions message length limit`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport(message = "x".repeat(201))))
        val response = postGzipBatch(batch)
        val body = response.bodyAsText()
        assertTrue(body.contains("200", ignoreCase = true)) {
            "Expected error body to mention message length limit 200, got: $body"
        }
    }

    // ---- validation: oversized id fields -----------------------------------

    /**
     * An [agentId] of exactly 128 characters must be accepted.
     */
    @Test
    fun `agentId of exactly 128 chars is accepted`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport(agentId = "a".repeat(128))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.NoContent, response.status)
    }

    /**
     * An [agentId] exceeding 128 characters must be rejected with 400.
     */
    @Test
    fun `agentId exceeding 128 chars returns 400`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport(agentId = "a".repeat(129))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    /**
     * A [taskId] exceeding 128 characters must be rejected with 400.
     */
    @Test
    fun `taskId exceeding 128 chars returns 400`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport(taskId = "t".repeat(129))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    /**
     * An [iterationId] exceeding 128 characters must be rejected with 400.
     */
    @Test
    fun `iterationId exceeding 128 chars returns 400`() = runTest {
        val batch = AgentErrorReportBatch(listOf(makeReport(iterationId = "i".repeat(129))))
        val response = postGzipBatch(batch)
        assertEquals(HttpStatusCode.BadRequest, response.status)
    }

    // ---- validation: malformed JSON ----------------------------------------

    /**
     * A request with a corrupted JSON body must return 400 (deserialization failure).
     * The server reads raw bytes and parses them — if the JSON is invalid the Jackson
     * call throws and Ktor responds with an error status.
     */
    @Test
    fun `malformed JSON body returns 400 or 500`() = runTest {
        val garbage = "{ not valid json !!".toByteArray()
        val response = client.post("${baseUrl()}/assigner/v2/task:report-error") {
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
        val response = client.post("${baseUrl()}/assigner/v2/task:report-error") {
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
