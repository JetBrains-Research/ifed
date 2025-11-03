// Use our custom Google Protobuf converter instead of kotlinx protobuf
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.assigner.api.proto.CreateTaskResponse
import org.jetbrains.ifed.assigner.api.proto.createTaskRequest
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.server.ProtobufConverter
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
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
        val response = client.post("http://localhost:$port/api/v1/tasks") {
            contentType(ContentType.Application.ProtoBuf)
            header(HttpHeaders.Accept, ContentType.Application.ProtoBuf.toString())
            setBody(createTaskRequest {
                population = "hello"
            })
        }

        assertEquals(HttpStatusCode.OK, response.status)
        val body = response.body<CreateTaskResponse>()
        assertEquals("test-task-id", body.taskId)
    }
}