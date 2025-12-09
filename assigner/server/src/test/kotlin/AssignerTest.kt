import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import com.google.longrunning.Operation
import io.grpc.netty.shaded.io.netty.handler.codec.compression.StandardCompressionOptions.deflate
import io.grpc.netty.shaded.io.netty.handler.codec.compression.StandardCompressionOptions.gzip
import io.ktor.client.*
import io.ktor.client.call.*
import io.ktor.client.engine.cio.*
import io.ktor.client.plugins.contentnegotiation.*
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.http.HttpHeaders.ContentEncoding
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
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.api.proto.*
import org.jetbrains.ifed.assigner.core.AssignerCoreV1Context
import org.jetbrains.ifed.assigner.core.AssignerCoreV2Context
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.serialize.ProtobufConverter
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.http.Computation
import org.jetbrains.ifed.driver.api.http.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.FederatedIteration
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.engine.api.ComputationEngine
import org.jetbrains.ifed.engine.api.ExecutionEngineType
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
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
      protocolV1 = AssignerCoreV1Context(),
      protocolV2 = AssignerCoreV2Context(Duration.ofSeconds(1), 100),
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
      install(ContentEncoding) {
        gzip()
        deflate()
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

  @Test
  fun testHealthCheck() = runTest {
    val port = server.port()
    val response = client.get("http://localhost:$port/")
    assertEquals(HttpStatusCode.OK, response.status)
    assertEquals("Ok", response.bodyAsText())
  }

  @Test
  fun testProtocolV1() = runTest {
    val iteration = runIteration(
      task = "test-task",
      population = "test/pop",
      version = "1.0.0",
      init = "37",
      agg = "sum",
      prepare = "square",
      finalize = "sum"
    )

    val eligibility = postProtoBody<EligibilityEvalTaskResponse>("/v1/eligibilityevaltasks/%2Ftest%2Fpop:request") {
      eligibilityEvalTaskRequest {
        populationName = "test/pop"
        clientVersion = clientVersion { versionCode = "1.0.0" }
      }
    }.apply {
      assertTrue(hasEligibilityEvalTask())

      val spec = PopulationEligibilitySpec.parseFrom(
        eligibilityEvalTask.populationEligibilitySpec.inlineResource.data
      )

      assertTrue(spec.isInitialized)
      assertEquals(1, spec.taskInfoCount)
      assertEquals("test-task", spec.getTaskInfo(0).taskName)
    }

    val session = eligibility.sessionId
    val performMultipleEndpoint = "/v1/populations/%2Ftest%2Fpop/taskassignments/$session:performmultiple"
    val assignment = postProtoBody<PerformMultipleTaskAssignmentsResponse>(performMultipleEndpoint) {
      performMultipleTaskAssignmentsRequest {
        sessionId = session
        taskNames.addAll(listOf("test-task"))
      }
    }.apply {
      assertEquals(1, taskAssignmentsList.size)
      assertEquals("test-task", taskAssignmentsList[0].taskName)
    }

    val task = assignment.taskAssignmentsList[0]
    val operation =
      postProtoBody<Operation>("/v1/aggregations/${task.aggregationId}/clients/${task.authorizationToken}:startdataupload") {
        startAggregationDataUploadRequest {
          aggregationId = task.aggregationId
          authorizationToken = task.authorizationToken
        }
      }

    val upload = StartAggregationDataUploadResponse.parseFrom(operation.response.value)
    storage.write(upload.resource.resourceName, "3".encodeToByteString())
    val submit = postProto("/v1/aggregations/${task.aggregationId}/clients/${task.authorizationToken}:submit") {
      submitAggregationResultRequest {
        aggregationId = task.aggregationId
        clientToken = task.authorizationToken
        resourceName = ""
      }
    }

    assertEquals(HttpStatusCode.OK, submit.status)
    val answer = storage.read(iteration.get().targetCheckpoint).decodeToString()
    assertEquals((37 * 37 + 3).toString(), answer)
  }

  @Test
  fun testProtocolV2() = runTest {
    val iteration = runIteration(
      task = "test-task",
      population = "test/pop",
      version = "1.0.0",
      init = "37",
      agg = "sum",
      prepare = "square",
      finalize = "sum"
    )

    val session = postHttpBody<AgentAssignment>("/v2/assigner/task:request") {
      AgentTaskRequest(
        population = "test/pop",
        version = Version(1, 0, 0),
      )
    }

    assertEquals(session.tasks.size, 1)
    val task = session.tasks.first()
    val decision = postHttpBody<AgentProposalDecision>("/v2/assigner/task:propose") {
      AgentProposal(
        agentId = session.agentId,
        iterationId = task.iterationId,
        sizeMb = 100
      )
    }

    assertNotNull(decision.upload)
    val upload = decision.upload!!
    val agentStorage = createArtifactStorage(upload.storage)
    val ref = agentStorage.write(upload.checkpoint, "3".encodeToByteString())
    val response = postHttp("/v2/assigner/task:submit") {
      AgentSubmission(
        agentId = session.agentId,
        iterationId = task.iterationId,
        checksum = ref.checksum
      )
    }

    assertEquals(HttpStatusCode.OK, response.status)
    val answer = storage.read(iteration.get().targetCheckpoint).decodeToString()
    assertEquals((37 * 37 + 3).toString(), answer)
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

  suspend fun runIteration(
    task: String,
    population: String,
    version: String,
    init: String,
    agg: String,
    prepare: String,
    finalize: String,
  ): CompletableFuture<FederatedIterationResult> {
    val iterationWorkflow = temporal.client.newWorkflowStub(
      FederatedIterationWorkflow::class.java,
      WorkflowOptions.newBuilder().setTaskQueue(EXECUTION_TASK_QUEUE).build()
    )

    val planRef = storage.write(
      "plan.pb", """
      {
        "agg": "$agg",
        "prepare": "$prepare",
        "finalize": "$finalize"
      }
    """.trimIndent().encodeToByteString()
    )
    val sourceCp = storage.write("source/cp", init.encodeToByteString())
    val fut = WorkflowClient.execute<FederatedIterationResult> {
      iterationWorkflow.execute(
        FederatedIteration(
          taskId = task,
          iterationNumber = 0,
          population = Population(
            name = population,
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
            argDatasets = emptyMap()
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

  suspend fun postProto(endpoint: String, body: () -> Any): HttpResponse {
    val url = "http://localhost:${server.port()}$endpoint"
    return client.post(url) {
      contentType(ContentType.Application.ProtoBuf)
      header(HttpHeaders.Accept, ContentType.Application.ProtoBuf.toString())
      setBody(body())
    }
  }

  suspend inline fun <reified T> postProtoBody(endpoint: String, noinline body: () -> Any): T {
    val response = postProto(endpoint, body)
    return response.body()
  }

  suspend fun postHttp(endpoint: String, body: () -> Any): HttpResponse {
    val url = "http://localhost:${server.port()}$endpoint"
    return client.post(url) {
      contentType(ContentType.Application.Json)
      header(HttpHeaders.Accept, ContentType.Application.Json.toString())
      setBody(body())
    }
  }

  suspend inline fun <reified T> postHttpBody(endpoint: String, noinline body: () -> Any): T {
    val response = postHttp(endpoint, body)
    return response.body()
  }
}
