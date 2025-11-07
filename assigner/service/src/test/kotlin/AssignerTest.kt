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
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.aggregator.core.AggregationActivityImpl
import org.jetbrains.ifed.aggregator.core.AggregationEngineContext
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageType
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.core.FederatedProtocolContext
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.server.ProtobufConverter
import org.jetbrains.ifed.driver.api.*
import org.jetbrains.ifed.driver.api.IntRange
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ComputationEngineType
import org.jetbrains.ifed.pubsub.gcp.server.StorageEmulator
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Testcontainers
class AssignerTest {
    val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

    @Container
    val temporal: TemporalServer = TemporalServer(rootDir)

    @Container
    val gcs = StorageEmulator("test-project", rootDir)

    lateinit var server: AssignerService
    lateinit var client: HttpClient
    lateinit var factory: WorkerFactory
    lateinit var storage: ArtifactStorage
    lateinit var storageSpec: ArtifactStorageType

    @OptIn(ExperimentalSerializationApi::class)
    @BeforeEach
    fun setUp() {
        gcs.bucketFactory.create("test-bucket")
        storageSpec = ArtifactStorageType.Gcs(
            projectId = "test-project",
            emulatorEndpoint = gcs.endpoint,
            bucketName = "test-bucket",
            prefix = "test/prefix",
        )

        storage = createArtifactStorage(storageSpec)
        val ctx = AssignerContext(
            temporalEndpoint = temporal.endpoint,
            protocol = FederatedProtocolContext()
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
        worker.registerActivitiesImplementations(AggregationActivityImpl(AggregationEngineContext()))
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

    @Test
    fun testCreateTask() = runTest {
        launchIterationWorkflow("test-task", "/test/prefix", "1.0.0")
        val response = post("/v1/eligibilityevaltasks/%2Ftest%2Fprefix:request") {
            eligibilityEvalTaskRequest {
                populationName = "/test/prefix"
                clientVersion = clientVersion {
                    versionCode = "1.0.0"
                }
            }
        }

        assertEquals(HttpStatusCode.OK, response.status)
        response.body<EligibilityEvalTaskResponse>().apply {
            assertTrue(hasEligibilityEvalTask())

            val spec = PopulationEligibilitySpec.parseFrom(
                eligibilityEvalTask.populationEligibilitySpec.inlineResource.data
            )

            assertTrue(spec.isInitialized)
            assertEquals(1, spec.taskInfoCount)
            assertEquals("test-task", spec.getTaskInfo(0).taskName)
        }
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

    @Test
    fun testPerformMultipleTaskAssignments() = runTest {
        launchIterationWorkflow("test-task", "/test/pop", "1.0.0")
        val eligibility = post("/v1/eligibilityevaltasks/%2Ftest%2Fpop:request") {
            eligibilityEvalTaskRequest {
                populationName = "/test/pop"
                clientVersion = clientVersion { versionCode = "1.0.0" }
            }
        }

        val session = eligibility.body<EligibilityEvalTaskResponse>().sessionId
        val response = post("/v1/populations/%2Ftest%2Fpop/taskassignments/$session:performmultiple") {
            performMultipleTaskAssignmentsRequest {
                sessionId = session
                taskNames.addAll(listOf("test-task"))
            }
        }

        assertEquals(HttpStatusCode.OK, response.status)
        response.body<PerformMultipleTaskAssignmentsResponse>().apply {
            assertEquals(1, taskAssignmentsList.size)
            assertEquals("test-task", taskAssignmentsList[0].taskName)
        }
    }

    @Test
    fun testReportEligibilityResultsStubbed() = runTest {
        val response = post("/v1/populations/pop/eligibilityevaltasks/123:reportresult") {
            reportEligibilityEvalTaskResultRequest {}
        }

        assertEquals(HttpStatusCode.OK, response.status)
    }

    @Test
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

    @Test
    fun testStartDataUpload() = runTest {
        launchIterationWorkflow("test-task", "/test/pop", "1.0.0")
        val eligibility = post("/v1/eligibilityevaltasks/%2Ftest%2Fpop:request") {
            eligibilityEvalTaskRequest {
                populationName = "/test/pop"
                clientVersion = clientVersion { versionCode = "1.0.0" }
            }
        }

        val session = eligibility.body<EligibilityEvalTaskResponse>().sessionId
        val assignment = post("/v1/populations/%2Ftest%2Fpop/taskassignments/$session:performmultiple") {
            performMultipleTaskAssignmentsRequest {
                sessionId = session
                taskNames.addAll(listOf("test-task"))
            }
        }

        val ta = assignment.body<PerformMultipleTaskAssignmentsResponse>().taskAssignmentsList[0]
        val startAggr = post("/v1/aggregations/${ta.aggregationId}/clients/${ta.authorizationToken}:startdataupload") {
            startAggregationDataUploadRequest {
                aggregationId = ta.aggregationId
                authorizationToken = ta.authorizationToken

            }
        }

        assertEquals(HttpStatusCode.OK, startAggr.status)
        startAggr.body<StartAggregationDataUploadResponse>().apply {
            assertEquals("test-task", clientToken)
        }
    }

    @Test
    fun testSubmit() = runTest {
        val iterFut = launchIterationWorkflow("test-task", "/test/pop", "1.0.0")
        val eligibility = post("/v1/eligibilityevaltasks/%2Ftest%2Fpop:request") {
            eligibilityEvalTaskRequest {
                populationName = "/test/pop"
                clientVersion = clientVersion { versionCode = "1.0.0" }
            }
        }

        val session = eligibility.body<EligibilityEvalTaskResponse>().sessionId
        val assignment = post("/v1/populations/%2Ftest%2Fpop/taskassignments/$session:performmultiple") {
            performMultipleTaskAssignmentsRequest {
                sessionId = session
                taskNames.addAll(listOf("test-task"))
            }
        }

        val ta = assignment.body<PerformMultipleTaskAssignmentsResponse>().taskAssignmentsList[0]
        val startAggr = post("/v1/aggregations/${ta.aggregationId}/clients/${ta.authorizationToken}:startdataupload") {
            startAggregationDataUploadRequest {
                aggregationId = ta.aggregationId
                authorizationToken = ta.authorizationToken

            }
        }

        storage.write("work/target/cp", "3".encodeToByteString())

        val sa = startAggr.body<StartAggregationDataUploadResponse>()
        val submit = post("/v1/aggregations/${ta.aggregationId}/clients/${sa.clientToken}:submit") {
            submitAggregationResultRequest {
                aggregationId = ta.aggregationId
                clientToken = sa.clientToken
                resourceName = "work/target/cp"
            }
        }

        assertEquals(HttpStatusCode.OK, submit.status)
        val answer = storage.read(iterFut.get().targetCheckpoint).decodeToString()
        assertEquals("3", answer)
    }


    private suspend fun waitUntilAssignable(workflow: FederatedIterationWorkflow) {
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

    private suspend fun launchIterationWorkflow(
        task: String,
        popName: String,
        version: String
    ): CompletableFuture<FederatedIterationResult> {
        val iterationWorkflow = temporal.client.newWorkflowStub(
            FederatedIterationWorkflow::class.java,
            WorkflowOptions.newBuilder().setTaskQueue("test").build()
        )

        val planRef = storage.write("plan.pb", """{"agg": "sum"}""".encodeToByteString())
        val sourceCp = storage.write("source/cp", "37".encodeToByteString())
        val fut = WorkflowClient.execute<FederatedIterationResult> {
            iterationWorkflow.execute(
                FederatedIteration(
                    taskId = task,
                    population = Population(
                        name = popName,
                        cardinality = IntRange(1, 1),
                        version = VersionRange.of(version)
                    ),
                    computation = Computation(
                        plan = planRef,
                        sourceCheckpoint = sourceCp,
                        targetCheckpoint = ArtifactReference("target/cp"),
                        workDir = "work",
                        engine = ComputationEngine(
                            type = ComputationEngineType.JSON,
                        )
                    ),
                    storage = storageSpec,
                )
            )
        }

        waitUntilAssignable(iterationWorkflow)
        return fut
    }
}