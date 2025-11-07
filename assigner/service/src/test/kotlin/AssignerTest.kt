// Use our custom Google Protobuf converter instead of kotlinx protobuf
import com.google.longrunning.Operation
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.worker.WorkerFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.core.FederatedProtocolContext
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.server.ProtobufConverter
import org.jetbrains.ifed.driver.api.*
import org.jetbrains.ifed.driver.api.IntRange
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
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
import java.time.Duration
import java.util.concurrent.TimeUnit

@Testcontainers
class AssignerTest {
    val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

    @Container
    val temporal: TemporalServer = TemporalServer(rootDir)

    lateinit var server: AssignerService
    lateinit var client: HttpClient
    lateinit var factory: WorkerFactory

    @OptIn(ExperimentalSerializationApi::class)
    @BeforeEach
    fun setUp() {
        val ctx = AssignerContext(
            temporalEndpoint = temporal.endpoint,
            protocol = FederatedProtocolContext(
                startToAssignTimeout = Duration.ofSeconds(100000), // todo revert
                assignToSubmitTimeout = Duration.ofSeconds(10),
            )
        )
        server = AssignerService(ctx)
        server.start()
        client = HttpClient(CIO) {
            install(ContentNegotiation) {
                register(ContentType.Application.ProtoBuf, ProtobufConverter())
            }
        }

        factory = WorkerFactory.newInstance(temporal.client)
        val worker = factory.newWorker("test")
        worker.registerWorkflowImplementationTypes(FederatedIterationWorkflowImpl::class.java)
        factory.start()
    }

    @AfterEach
    fun tearDown() {
        factory.shutdown()
        factory.awaitTermination(10, TimeUnit.SECONDS)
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

    suspend fun waitUntilAssignable(workflow: FederatedIterationWorkflow) {
        val stub = WorkflowStub.fromTyped(workflow)
        while (true) {
            val description = stub.describe()
            val assignable = description.typedSearchAttributes.get(SearchAttrs.ASSIGNABLE)
            if (assignable == true) {
                break
            }
            delay(100)
        }
    }

    @Test
    fun testCreateTask() = runTest {
        val iterationWorkflow = temporal.client.newWorkflowStub(
            FederatedIterationWorkflow::class.java,
            WorkflowOptions.newBuilder().setTaskQueue("test").build()
        )

        WorkflowClient.execute {
            iterationWorkflow.execute(
                FederatedIteration(
                    taskId = "parentTask1",
                    population = Population(
                        name = "test.pop",
                        cardinality = IntRange(1, 1),
                        version = VersionRange(Version.parse("1.0.0"), Version.parse("2.0.0"))
                    ),
                    computation = Computation(
                        startToAssignTimeout = Duration.ofSeconds(100000), // todo: revert
                    )
                )
            )
        }

        waitUntilAssignable(iterationWorkflow)

        val response = post("/v1/eligibilityevaltasks/test.pop:request") {
            eligibilityEvalTaskRequest {
                populationName = "test.pop"
                clientVersion = clientVersion {
                    versionCode = "1.0.0"
                }
            }
        }

        assertEquals(HttpStatusCode.OK, response.status)
        response.body<EligibilityEvalTaskResponse>().apply {
            assertTrue(hasEligibilityEvalTask())
        }
        //assertEquals("test-task-id", body.sessionId)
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