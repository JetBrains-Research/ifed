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
import org.jetbrains.ifed.assigner.api.proto.EligibilityEvalTaskResponse
import org.jetbrains.ifed.assigner.api.proto.StartTaskAssignmentResponse
import org.jetbrains.ifed.assigner.api.proto.eligibilityEvalTaskRequest
import org.jetbrains.ifed.assigner.api.proto.startTaskAssignmentRequest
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
        val ctx = AssignerContext(temporalEndpoint = temporal.endpoint)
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

    @Test
    fun testHealthCheck() = runTest {
        val port = server.port()
        val response = client.get("http://localhost:$port/")
        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("Ok", response.bodyAsText())
    }

    @Test
    fun testCreateTask() = runTest {
        val port = server.port()
        val response = client.post("http://localhost:$port/v1/eligibilityevaltasks/hello:request") {
            contentType(ContentType.Application.ProtoBuf)
            header(HttpHeaders.Accept, ContentType.Application.ProtoBuf.toString())
            setBody(eligibilityEvalTaskRequest {
                populationName = "hello"
            })
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.body<EligibilityEvalTaskResponse>()
        assertEquals("test-task-id", body.sessionId)
    }

    @Test
    fun testStartAssignmentIsNotSupported() = runTest {
        val port = server.port()
        val response = client.post("http://localhost:$port/v1/populations/my-pop/taskassignments/ses-id:start") {
            contentType(ContentType.Application.ProtoBuf)
            header(HttpHeaders.Accept, ContentType.Application.ProtoBuf.toString())
            setBody(startTaskAssignmentRequest {})
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val operation = response.body<Operation>()
        assertTrue(operation.name.startsWith("operations/"))
        val staResp = assertDoesNotThrow {
            operation.response.unpack(StartTaskAssignmentResponse::class.java)
        }

        assertTrue(staResp.rejectionInfo != null)
    }
}