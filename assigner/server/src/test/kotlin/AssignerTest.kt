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

@Tag("big")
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

  /**
   * Capability matcher logic itself is covered by [CapabilityMatcherTest] (37 unit
   * tests). What this integration test pins down is the end-to-end wiring:
   * iteration's [Requirements] reach Temporal as a search attribute, the assigner
   * filters tasks against the agent's declared [Capabilities], and the surviving
   * task carries the original requirements back to the agent.
   *
   * Three iterations on three populations exercise all three relevant branches
   * (matched / unmatched / no-requirement) within a single Testcontainers cycle.
   */
  @Test
  fun `capability requirements filter task assignment based on agent capabilities`() = runTest {
    runIteration(task = "cap-match", population = "/cap/match", version = "1.0.0", init = 1,
      require = Requirements(memoryMb = 4096))
    runIteration(task = "cap-gpu", population = "/cap/gpu", version = "1.0.0", init = 1,
      require = Requirements(gpu = true))
    runIteration(task = "cap-none", population = "/cap/none", version = "1.0.0", init = 1,
      require = Requirements())

    // Matched: agent has 8192 MB ≥ required 4096 → 1 task, requirements echoed back.
    val matched = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "cap/match",
        version = Version(1, 0, 0),
        capabilities = Capabilities(
          hardware = HardwareCapabilities(memoryMb = 8192),
          engine = EngineCapabilities(kotlin = true),
        ),
      )
    }
    assertEquals(1, matched.tasks.size)
    assertEquals(Requirements(memoryMb = 4096), matched.tasks.first().policy.require)

    // Unmatched: agent has no GPU → task filtered out.
    val unmatched = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "cap/gpu",
        version = Version(1, 0, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }
    assertEquals(0, unmatched.tasks.size)

    // No requirement: agent with minimal capabilities still gets the task.
    val none = postHttpBody<AgentAssignment>("/assigner/v2/task:request") {
      AgentTaskRequest(
        population = "cap/none",
        version = Version(1, 0, 0),
        capabilities = Capabilities(engine = EngineCapabilities(kotlin = true)),
      )
    }
    assertEquals(1, none.tasks.size)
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
    return response.body()
  }
}
