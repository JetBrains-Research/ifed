import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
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
import kotlinx.io.bytestring.ByteString
import kotlinx.serialization.Serializable
import org.jetbrains.ifed.artifactStorage.api.ArtifactReference
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.assigner.api.http.*
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.serialize.ProtobufConverter
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.serialize.fromProto
import org.jetbrains.ifed.common.serialize.toProto
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.common.types.AssignSeparationPolicy
import org.jetbrains.ifed.common.types.Capabilities
import org.jetbrains.ifed.common.types.EngineCapabilities
import org.jetbrains.ifed.common.types.HardwareCapabilities
import org.jetbrains.ifed.common.types.Requirements
import org.jetbrains.ifed.common.types.ComputationPolicy
import org.jetbrains.ifed.driver.api.http.FederatedIterationResult
import org.jetbrains.ifed.driver.api.temporal.FederatedIterationWorkflow
import org.jetbrains.ifed.driver.api.temporal.SearchAttrs
import org.jetbrains.ifed.driver.api.temporal.WorkflowComputation
import org.jetbrains.ifed.driver.api.temporal.WorkflowIteration
import org.jetbrains.ifed.driver.core.FederatedIterationWorkflowImpl
import org.jetbrains.ifed.engine.api.common.ComputationEngine
import org.jetbrains.ifed.engine.api.common.ExecutionEngineType
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineConfig
import org.jetbrains.ifed.engine.factory.inproc.server.InprocServerEngineFactory
import org.jetbrains.ifed.executor.api.Constants.Companion.EXECUTION_TASK_QUEUE
import org.jetbrains.ifed.executor.core.ExecutionActivityImpl
import org.jetbrains.ifed.population.Population
import org.jetbrains.ifed.population.Version
import org.jetbrains.ifed.population.VersionRange
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

@Serializable
data class ServerState(val value: Int)

@Serializable
data class AgentState(val value: Int)

@Testcontainers
@Tag("docker")
class AssignerTest {
  companion object {
    private val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

    @JvmStatic
    @Container
    val temporal: TemporalServer = TemporalServer(rootDir)

    @JvmStatic
    @Container
    val gcs = StorageEmulator("test-project", "test-bucket", rootDir)
  }

  @TempDir
  lateinit var tempDir: Path

  lateinit var server: AssignerService
  lateinit var client: HttpClient
  lateinit var workers: WorkerFactory
  lateinit var storage: ArtifactStorage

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
    storage = gcs.storage()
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
    val engines = InprocServerEngineFactory(InprocServerEngineConfig())
    worker.registerActivitiesImplementations(ExecutionActivityImpl(engines, tempDir))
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
  fun testHttpBodyReportsStatusBeforeDecoding() = runTest {
    val failure = try {
      postHttpBody<Map<String, String>>("/missing-test-endpoint") { emptyMap<String, String>() }
      null
    } catch (error: AssertionError) {
      error
    }
    assertNotNull(failure)
    assertEquals(true, failure.message.orEmpty().contains("POST /missing-test-endpoint returned 404"))
  }

  @Test
  fun testIFedProtocol() = runTest {
    val iteration = runIteration(
      task = "test-task",
      population = "/test/pop",
      version = "1.0.0",
      init = 37,
    )

    val session = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "test/pop",
        version = Version(1, 0, 0),
        runtimeVersion = Version(2, 1, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }

    assertEquals(1, session.tasks.size)
    val task = session.tasks.first()
    val decision = postHttpBody<AgentProposalDecision>("/assigner/v2/task:propose") {
      AgentProposal(
        agentId = session.agentId,
        iterationId = task.iterationId,
        sizeMb = 100
      )
    }

    assertNotNull(decision.upload)
    val upload = decision.upload!!
    val agentStorage = createArtifactStorage(upload.storage)
    val ref = agentStorage.write(
      upload.path,
      AgentState(3).toProto().toByteArray().inputStream()
    )
    val response = postHttp("/assigner/v2/task:submit") {
      AgentSubmission(
        agentId = session.agentId,
        iterationId = task.iterationId,
        checksum = ref.checksum
      )
    }

    assertEquals(HttpStatusCode.OK, response.status)
    val answer = storage.read(iteration.get().targetState).use { fromProto<ServerState>(ByteString(it.readBytes())) }
    assertEquals(37 * 37 + 3, answer.value)
  }

  @Test
  fun `task with matching capability requirements is returned to agent`() = runTest {
    // Start an iteration that requires at least 4096 MB of memory
    runIteration(
      task = "cap-task-match",
      population = "/cap/match",
      version = "1.0.0",
      init = 1,
      require = Requirements(memoryMb = 4096),
    )

    // Agent declares 8192 MB — satisfies the requirement
    val session = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "cap/match",
        version = Version(1, 0, 0),
        runtimeVersion = Version(2, 1, 0),
        capabilities = Capabilities(
          hardware = HardwareCapabilities(memoryMb = 8192),
          engine = EngineCapabilities(kotlin = true),
        ),
      )
    }

    assertEquals(1, session.tasks.size)
    assertEquals(
      Requirements(memoryMb = 4096),
      session.tasks.first().policy.require,
    )
  }

  @Test
  fun `task with unmatched capability requirements is filtered out`() = runTest {
    // Start an iteration that requires a GPU to be present
    runIteration(
      task = "cap-task-filtered",
      population = "/cap/filtered",
      version = "1.0.0",
      init = 1,
      require = Requirements(gpu = true),
    )

    // Agent does not declare gpu capability — requirement is not satisfied
    val session = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "cap/filtered",
        version = Version(1, 0, 0),
        runtimeVersion = Version(2, 1, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }

    assertEquals(0, session.tasks.size)
  }

  @Test
  fun `task with no capability requirements is returned to any agent`() = runTest {
    // Start an iteration with empty capability requirements
    runIteration(
      task = "cap-task-any",
      population = "/cap/any",
      version = "1.0.0",
      init = 1,
      require = Requirements(),
    )

    // Agent declares no capabilities at all
    val session = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "cap/any",
        version = Version(1, 0, 0),
        runtimeVersion = Version(2, 1, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }

    assertEquals(1, session.tasks.size)
  }

  @Test
  fun `task with runtimeVersion requirement matching agent is assigned`() = runTest {
    runIteration(
      task = "rv-match",
      population = "/rv/match",
      version = "1.0.0",
      init = 1,
      require = Requirements(runtimeVersion = "2.*"),
    )

    // Agent reports runtimeVersion 2.1.0 — satisfies 2.*
    val session = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "rv/match",
        version = Version(1, 0, 0),
        runtimeVersion = Version(2, 1, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }

    assertEquals(1, session.tasks.size)
  }

  @Test
  fun `task with runtimeVersion requirement not matching agent is not assigned`() = runTest {
    runIteration(
      task = "rv-mismatch",
      population = "/rv/mismatch",
      version = "1.0.0",
      init = 1,
      require = Requirements(runtimeVersion = "3.*"),
    )

    // Agent reports runtimeVersion 2.1.0 — does NOT satisfy 3.*
    val session = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "rv/mismatch",
        version = Version(1, 0, 0),
        runtimeVersion = Version(2, 1, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }

    assertEquals(0, session.tasks.size)
  }

  @Test
  fun `malformed runtimeVersion excludes that task but poll cycle still assigns other valid tasks`() = runTest {
    // Security fix: a task with an invalid range must not crash the whole poll cycle.
    // Two tasks in the same population: one malformed (must be excluded), one valid (must be assigned).
    runIteration(
      task = "rv-bad-spec",
      population = "/rv/mixed",
      version = "1.0.0",
      init = 1,
      require = Requirements(runtimeVersion = "garbage"),
    )
    runIteration(
      task = "rv-good-spec",
      population = "/rv/mixed",
      version = "1.0.0",
      init = 2,
      require = Requirements(),
    )

    // Agent satisfies "rv-good-spec" but must not receive "rv-bad-spec".
    // If the poller threw on the malformed spec, zero tasks would be returned.
    val session = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "rv/mixed",
        version = Version(1, 0, 0),
        runtimeVersion = Version(2, 1, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }

    assertEquals(1, session.tasks.size)
    assertEquals("rv-good-spec", session.tasks.first().taskId)
  }

  @Test
  fun `single malformed runtimeVersion task does not crash poll cycle — assign returns cleanly`() = runTest {
    // Guard: poller must not throw when the only visible task has a malformed runtime-version spec.
    runIteration(
      task = "rv-only-bad",
      population = "/rv/onlybad",
      version = "1.0.0",
      init = 1,
      require = Requirements(runtimeVersion = "2..1"),
    )

    // The long-poll must return normally (no 500/hang) with zero tasks.
    val session = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "rv/onlybad",
        version = Version(1, 0, 0),
        runtimeVersion = Version(2, 1, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }

    assertEquals(0, session.tasks.size)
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
    init: Int,
    require: Requirements = Requirements(),
  ): CompletableFuture<FederatedIterationResult> {
    val iterationWorkflow = temporal.client.newWorkflowStub(
      FederatedIterationWorkflow::class.java,
      WorkflowOptions.newBuilder().setTaskQueue(EXECUTION_TASK_QUEUE).build()
    )

    val code = """
      data class ServerState(val value: Int)
      data class AgentState(val value: Int)
      data class IntermediateState(val value: Int)
      data class AggregatedState(val sum: Int)

      fun prepare(serverState: ServerState): Pair<AgentState, IntermediateState> {
        val squared = serverState.value * serverState.value
        return AgentState(squared) to IntermediateState(squared)
      }

      fun aggregate(checkpoints: Sequence<AgentState>): AggregatedState {
        return AggregatedState(checkpoints.sumOf { it.value })
      }

      fun finalize(aggregatedState: AggregatedState, intermediateState: IntermediateState): ServerState {
        return ServerState(aggregatedState.sum + intermediateState.value)
      }
    """

    val planRef = storage.upload(compile(code, tempDir.toFile()), "plan.pb")
    val sourceCp = storage.write(
      "source/cp",
      ServerState(init).toProto().toByteArray().inputStream()
    )
    val fut = WorkflowClient.execute<FederatedIterationResult> {
      val spec = ArtifactStorageSpec.Gcs(
        projectId = gcs.projectId,
        endpoint = gcs.endpoint,
        bucketName = gcs.bucketName,
        prefix = "",
      )

      iterationWorkflow.execute(
        WorkflowIteration(
          taskId = task,
          iterationNumber = 0,
          population = Population(
            name = population,
            cardinality = 1,
            version = VersionRange.of(version)
          ),
          computation = WorkflowComputation(
            engine = ComputationEngine(type = ExecutionEngineType.KOTLIN),
            workDir = "work",
            serverPlan = planRef,
            agentPlan = ArtifactReference("", ""),
            sourceState = sourceCp,
            policy = ComputationPolicy(emptyList(), AssignSeparationPolicy(0), require),
          ),
          storage = spec,
          targetState = "target/cp",
          accessTtl = Duration.ofMinutes(10),
          metrics = null,
        )
      )
    }

    waitUntilAssignable(iterationWorkflow)
    return fut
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
    if (!response.status.isSuccess()) {
      throw AssertionError("POST $endpoint returned ${response.status}: ${response.bodyAsText()}")
    }
    return response.body()
  }
}
