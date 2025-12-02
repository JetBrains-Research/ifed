// Use our custom Google Protobuf converter instead of kotlinx protobuf
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.google.longrunning.Operation
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.jackson.*
import io.temporal.client.WorkflowClient
import io.temporal.client.WorkflowOptions
import io.temporal.client.WorkflowStub
import io.temporal.worker.WorkerFactory
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.decodeToString
import kotlinx.io.bytestring.encodeToByteString
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.assigner.api.http.AgentRequest
import org.jetbrains.ifed.assigner.api.http.AgentSession
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.core.FederatedProtocolV1Context
import org.jetbrains.ifed.assigner.core.FederatedProtocolV2Context
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.serialize.ProtobufConverter
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.http.*
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Testcontainers
class AssignerTest {
  val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

  @Container
  val temporal: TemporalServer = TemporalServer(rootDir)

  @Container
  val gcs = StorageEmulator("test-project", "test-bucket", rootDir)

  @TempDir
  lateinit var tempDir: Path

  lateinit var server: AssignerService
  lateinit var client: HttpClient
  lateinit var workers: WorkerFactory
  lateinit var storage: ArtifactStorage

  @OptIn(ExperimentalSerializationApi::class)
  @BeforeEach
  fun setUp() {
    storage = gcs.storage()
    val ctx = AssignerContext(
      temporalEndpoint = temporal.endpoint,
      protocolV1 = FederatedProtocolV1Context(),
      protocolV2 = FederatedProtocolV2Context(Duration.ofSeconds(1), 1),
    )
    server = AssignerService(ctx)
    server.start()
    client = HttpClient(CIO) {
      install(ContentNegotiation) {
        register(ContentType.Application.ProtoBuf, ProtobufConverter())
        jackson {
          registerKotlinModule()
          registerModule(durationModule)
          configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)
        }
      }
    }

    workers = WorkerFactory.newInstance(temporal.client)
    val worker = workers.newWorker(EXECUTION_TASK_QUEUE)
    worker.registerWorkflowImplementationTypes(FederatedIterationWorkflowImpl::class.java)
    worker.registerActivitiesImplementations(ExecutionActivityImpl(ServerEngineContext(tempDir)))
    workers.start()
  }

  @AfterEach
  fun tearDown() {
    workers.shutdown()
    workers.awaitTermination(10, TimeUnit.SECONDS)
    client.close()
    server.close()
  }

  suspend fun postProto(endpoint: String, body: () -> Any): HttpResponse {
    val url = "http://localhost:${server.port()}$endpoint"
    return client.post(url) {
      contentType(ContentType.Application.ProtoBuf)
      header(HttpHeaders.Accept, ContentType.Application.ProtoBuf.toString())
      setBody(body())
    }
  }

  suspend inline fun <reified T> postHttp(endpoint: String, noinline body: () -> Any): T {
    val url = "http://localhost:${server.port()}$endpoint"
    val response = client.post(url) {
      contentType(ContentType.Application.Json)
      header(HttpHeaders.Accept, ContentType.Application.Json.toString())
      setBody(body())
    }

    return response.body()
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
    runIteration("test-task", "test/prefix", "1.0.0")
    val response = postProto("/v1/eligibilityevaltasks/%2Ftest%2Fprefix:request") {
      eligibilityEvalTaskRequest {
        populationName = "test/prefix"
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
    val response = postProto("/v1/populations/my-pop/taskassignments/ses-id:start") {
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
    runIteration("test-task", "test/pop", "1.0.0")
    val eligibility = postProto("/v1/eligibilityevaltasks/%2Ftest%2Fpop:request") {
      eligibilityEvalTaskRequest {
        populationName = "test/pop"
        clientVersion = clientVersion { versionCode = "1.0.0" }
      }
    }

    val session = eligibility.body<EligibilityEvalTaskResponse>().sessionId
    val response = postProto("/v1/populations/%2Ftest%2Fpop/taskassignments/$session:performmultiple") {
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
    val response = postProto("/v1/populations/pop/eligibilityevaltasks/123:reportresult") {
      reportEligibilityEvalTaskResultRequest {}
    }

    assertEquals(HttpStatusCode.OK, response.status)
  }

  @Test
  fun testReportTaskResults() = runTest {
    val response = postProto("/v1/populations/pop/taskassignments/123:reportresult") {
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
    runIteration("test-task", "test/pop", "1.0.0")
    val eligibility = postProto("/v1/eligibilityevaltasks/%2Ftest%2Fpop:request") {
      eligibilityEvalTaskRequest {
        populationName = "test/pop"
        clientVersion = clientVersion { versionCode = "1.0.0" }
      }
    }

    val session = eligibility.body<EligibilityEvalTaskResponse>().sessionId
    val assignment = postProto("/v1/populations/%2Ftest%2Fpop/taskassignments/$session:performmultiple") {
      performMultipleTaskAssignmentsRequest {
        sessionId = session
        taskNames.addAll(listOf("test-task"))
      }
    }

    val ta = assignment.body<PerformMultipleTaskAssignmentsResponse>().taskAssignmentsList[0]
    val startAggr = postProto("/v1/aggregations/${ta.aggregationId}/clients/${ta.authorizationToken}:startdataupload") {
      startAggregationDataUploadRequest {
        aggregationId = ta.aggregationId
        authorizationToken = ta.authorizationToken
      }
    }

    assertEquals(HttpStatusCode.OK, startAggr.status)
  }

  @Test
  fun testSubmit() = runTest {
    val iterFut = runIteration("test-task", "test/pop", "1.0.0")
    val eligibility = postProto("/v1/eligibilityevaltasks/%2Ftest%2Fpop:request") {
      eligibilityEvalTaskRequest {
        populationName = "test/pop"
        clientVersion = clientVersion { versionCode = "1.0.0" }
      }
    }

    val session = eligibility.body<EligibilityEvalTaskResponse>().sessionId
    val assignment = postProto("/v1/populations/%2Ftest%2Fpop/taskassignments/$session:performmultiple") {
      performMultipleTaskAssignmentsRequest {
        sessionId = session
        taskNames.addAll(listOf("test-task"))
      }
    }

    val ta = assignment.body<PerformMultipleTaskAssignmentsResponse>().taskAssignmentsList[0]
    val sdu = postProto("/v1/aggregations/${ta.aggregationId}/clients/${ta.authorizationToken}:startdataupload") {
      startAggregationDataUploadRequest {
        aggregationId = ta.aggregationId
        authorizationToken = ta.authorizationToken
      }
    }

    val sadur = StartAggregationDataUploadResponse.parseFrom(sdu.body<Operation>().response.value)
    storage.write(sadur.resource.resourceName, "3".encodeToByteString())
    val submit = postProto("/v1/aggregations/${ta.aggregationId}/clients/${ta.authorizationToken}:submit") {
      submitAggregationResultRequest {
        aggregationId = ta.aggregationId
        clientToken = ta.authorizationToken
        resourceName = ""
      }
    }

    assertEquals(HttpStatusCode.OK, submit.status)
    val answer = storage.read(iterFut.get().targetCheckpoint).decodeToString()
    assertEquals((37 * 37 + 3).toString(), answer)
  }

  @Test
  fun testProtocolV2() = runTest {
    val iteration = runIteration("test-task", "test/pop", "1.0.0")

    val session = postHttp<AgentSession>("/v2/assigner/task:request") {
      AgentRequest(
        population = "test/pop",
        version = Version(1, 0, 0),
      )
    }

    assertEquals(session.tasks.size, 1)
    /*val assignment = post("/v1/populations/%2Ftest%2Fpop/taskassignments/$session:performmultiple") {
      performMultipleTaskAssignmentsRequest {
        sessionId = session
        taskNames.addAll(listOf("test-task"))
      }
    }

    val ta = assignment.body<PerformMultipleTaskAssignmentsResponse>().taskAssignmentsList[0]
    val sdu = post("/v1/aggregations/${ta.aggregationId}/clients/${ta.authorizationToken}:startdataupload") {
      startAggregationDataUploadRequest {
        aggregationId = ta.aggregationId
        authorizationToken = ta.authorizationToken
      }
    }

    val sadur = StartAggregationDataUploadResponse.parseFrom(sdu.body<Operation>().response.value)
    storage.write(sadur.resource.resourceName, "3".encodeToByteString())
    val submit = post("/v1/aggregations/${ta.aggregationId}/clients/${ta.authorizationToken}:submit") {
      submitAggregationResultRequest {
        aggregationId = ta.aggregationId
        clientToken = ta.authorizationToken
        resourceName = ""
      }
    }

    assertEquals(HttpStatusCode.OK, submit.status)
    val answer = storage.read(iteration.get().targetCheckpoint).decodeToString()
    assertEquals((37 * 37 + 3).toString(), answer)*/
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

  private suspend fun runIteration(
    task: String,
    popName: String,
    version: String
  ): CompletableFuture<FederatedIterationResult> {
    val iterationWorkflow = temporal.client.newWorkflowStub(
      FederatedIterationWorkflow::class.java,
      WorkflowOptions.newBuilder().setTaskQueue(EXECUTION_TASK_QUEUE).build()
    )

    val planRef = storage.write(
      "plan.pb", """
      {
        "agg": "sum",
        "prepare": "square",
        "finalize": "sum"
      }
    """.trimIndent().encodeToByteString()
    )
    val sourceCp = storage.write("source/cp", "37".encodeToByteString())
    val fut = WorkflowClient.execute<FederatedIterationResult> {
      iterationWorkflow.execute(
        FederatedIteration(
          taskId = task,
          iterationNumber = 0,
          population = Population(
            name = popName,
            cardinality = 1,
            version = VersionRange.of(version)
          ),
          computation = Computation(
            engine = ComputationEngine(type = ExecutionEngineType.JSON),
            workDir = "work",
            serverPlan = planRef,
            agentPlan = ArtifactReference("", ""),
            sourceCheckpoint = sourceCp,
            targetCheckpoint = "target/cp",
            heartbeatTimeout = Duration.ofSeconds(10),
            policy = ComputationPolicy(null, null),
          ),
          storage = ArtifactStorageSpec.Gcs(
            projectId = gcs.projectId,
            endpoint = gcs.endpoint,
            bucketName = gcs.bucketName,
            prefix = "",
          ),
        )
      )
    }

    waitUntilAssignable(iterationWorkflow)
    return fut
  }
}
