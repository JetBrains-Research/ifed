// Use our custom Google Protobuf converter instead of kotlinx protobuf
import com.google.longrunning.Operation
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.core.FederatedProtocolContext
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.server.ProtobufConverter
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path

@Testcontainers
class AssignerTest {
    val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

    @Container
    val temporal: TemporalServer = TemporalServer(rootDir)

    lateinit var server: AssignerService
    lateinit var client: HttpClient

    @OptIn(ExperimentalSerializationApi::class)
    @BeforeEach
    fun setUp() {
        val ctx = AssignerContext(
            temporalEndpoint = temporal.endpoint,
            protocol = FederatedProtocolContext("")
        )
        server = AssignerService(ctx)
        server.start()
        client = HttpClient(CIO) {
            install(ContentNegotiation) {
                // Register server-side converter on the client to support Google Protobuf
                register(ContentType.Application.ProtoBuf, ProtobufConverter())
            }
        }
    }

    @AfterEach
    fun tearDown() {
        client.close()
        server.close()
    }

    suspend fun post(endpoint: String, body: () -> Any): HttpResponse {
        val url = "http://localhost:${server.port()}$endpoint"
        return client.post(url) {
            contentType(ContentType.Application.ProtoBuf)
            header(HttpHeaders.Accept, ContentType.Application.ProtoBuf.toString())
            setBody(body())
        }
    }

    @Test
    fun testHealthCheck() = runTest {
        val port = server.port()
        val response = client.get("http://localhost:$port/")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Ok", response.bodyAsText())
    }

    //@Test
    fun testCreateTask() = runTest {
        val response = post("/v1/eligibilityevaltasks/hello:request") {
            eligibilityEvalTaskRequest {
                populationName = "hello"
            }
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.body<EligibilityEvalTaskResponse>()
        assertEquals("test-task-id", body.sessionId)
    }

    @Test
    fun testStartAssignmentIsNotSupported() = runTest {
        val response = post("/v1/populations/my-pop/taskassignments/ses-id:start") {
            startTaskAssignmentRequest {}
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val operation = response.body<Operation>()
        assertTrue(operation.name.startsWith("operations/"))
        val staResp = assertDoesNotThrow {
            operation.response.unpack(StartTaskAssignmentResponse::class.java)
        }

        assertTrue(staResp.rejectionInfo != null)
    }

    //@Test
    fun testPerformMultipleTaskAssignments() = runTest {
        val response = post("/v1/populations/my-pop/taskassignments/123:performmultiple") {
            performMultipleTaskAssignmentsRequest {
                sessionId = "123"
            }
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.body<PerformMultipleTaskAssignmentsResponse>()
        assertTrue(body.taskAssignmentsList.isNotEmpty())
        assertTrue(body.taskAssignmentsList.all { it.sessionId == "123" })
    }

    @Test
    fun testReportEligibilityResultsStubbed() = runTest {
        val response = post("/v1/populations/pop/eligibilityevaltasks/123:reportresult") {
            reportEligibilityEvalTaskResultRequest {}
        }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    //@Test
    fun testReportTaskResults() = runTest {
        val response = post("/v1/populations/pop/taskassignments/123:reportresult") {
            reportTaskResultRequest {
                populationName = "pop"
                sessionId = "123"
            }
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertDoesNotThrow { response.body<ReportTaskResultResponse>() }
    }
}