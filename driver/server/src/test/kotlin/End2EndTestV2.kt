import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.io.bytestring.ByteString
import kotlinx.io.bytestring.decodeToString
import kotlinx.serialization.ExperimentalSerializationApi
import org.jetbrains.ifed.agent.hive.AgentHiveControl
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.assigner.core.AssignerCoreV1Context
import org.jetbrains.ifed.assigner.core.AssignerCoreV2Context
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.driver.service.DriverContext
import org.jetbrains.ifed.driver.service.DriverService
import org.jetbrains.ifed.executor.core.ServerEngineContext
import org.jetbrains.ifed.executor.service.ExecutorContext
import org.jetbrains.ifed.executor.service.ExecutorService
import org.jetbrains.ifed.temporal.server.TemporalServer
import org.jetbrains.ifed.tool.compile
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration

@Testcontainers
class End2EndTestV2 {
  val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))
  val cacheDir: Path = rootDir.resolve("build/test-cache/binaries").also {
    it.toFile().mkdirs()
  }

  @Container
  val temporal: TemporalServer = TemporalServer(rootDir)

  @Container
  val gcs = StorageEmulator("test-project", "test-bucket", rootDir)

  @TempDir
  lateinit var tempDir: Path
  lateinit var driver: DriverService
  lateinit var assigner: AssignerService
  lateinit var executor: ExecutorService
  lateinit var storage: ArtifactStorage

  val mapper: ObjectMapper = ObjectMapper()
    .registerKotlinModule()
    .registerModule(durationModule)
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  @OptIn(ExperimentalSerializationApi::class)
  @BeforeEach
  fun setUp() {
    storage = gcs.storage()
    driver = DriverService(DriverContext(temporalEndpoint = temporal.endpoint)).also { it.start() }
    executor = ExecutorService(ExecutorContext(temporal.endpoint, ServerEngineContext(tempDir))).also { it.start() }
    assigner = AssignerService(
      AssignerContext(
        port = 55505, // @note we have to set an explicit port here to resolve a hen-egg problem with agent callbacks
        temporalEndpoint = temporal.endpoint,
        protocolV1 = AssignerCoreV1Context(
          agentCallbackEndpoint = "http://localhost:55505",
          storageMirrorAgent = gcs.endpoint,
        ),
        protocolV2 = AssignerCoreV2Context(
          agentPollInterval = Duration.ofSeconds(1),
          contributionSizeLimitMb = 1
        )
      )
    ).also { it.start() }
  }

  @AfterEach
  fun tearDown() {
    assigner.close()
    executor.close()
    driver.close()
  }

  fun resource(path: String): Path = Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
    "Resource not found: $path"
  }.toURI())

  fun resourceBytes(path: String): ByteString = ByteString(resource(path).toFile().readBytes())

  fun readTaskSpec(path: String): FederatedTask = mapper.readValue(resource(path).toFile())

  @Test
  fun testEndToEnd() = runTest {
    val code = """
      data class ServerState(val totalCount: Int)
      data class AgentState(val count: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class DataRecord(val num: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(serverState: ServerState) = (AgentState(0) to InterState(interCount = serverState.totalCount))
      fun federate(state: AgentState, data: Sequence<DataRecord>) = AgentState(state.count + data.sumOf { it.num })
      fun aggregate(agentStates: Sequence<AgentState>) = AggrState(agentStates.map { it.count }.sum())
      fun finalize(aggrState: AggrState, interState: InterState) = ServerState(aggrState.aggCount + interState.interCount)
    """

    val plan = compile(code, tempDir.toFile()).let { storage.write("source/plan.pb", it) }
    val task = readTaskSpec("input/task-kotlin.json").let {
      it.copy(
        computation = it.computation.copy(serverPlan = plan),
        storage = (it.storage as ArtifactStorageSpec.Gcs).copy(endpoint = gcs.endpoint)
      )
    }

    val client = DriverClient("http://localhost:${driver.port()}")
    var status = client.createTask(task)
    val agents = runAgents()
    while (!status.isFinished()) {
      delay(1000)
      status = client.getTaskStatus(status.taskId)
    }

    agents.stop()
    agents.wait()
    assertEquals(null, status.error)
    assertNotNull(status.result)

    val actual = storage.read(status.result!!.targetState)
    val expected = resourceBytes("output/result.ckpt")
    //File("/tmp/ifed-expected-kotlin").writeBytes(actual.toByteArray())
    assertEquals(expected.decodeToString(), actual.decodeToString())
  }

  suspend fun runAgents(): AgentHiveControl {
    val agentPath = cacheDir.resolve("agent")
    val populationDir = resource("input/agent-hive")
    val assignerPort = assigner.port()
    val assignerEndpoint = "http://localhost:$assignerPort"
    return AgentHiveControl().apply {
      downloadBinary("0.0.14", cacheDir.resolve("agent"))
      val agents = prepareRuntimesV1(
        serverEndpoint = assignerEndpoint,
        populationDir = populationDir,
        agentPath = agentPath,
        tmpDir = tempDir
      )

      runAll(agents)
    }
  }
}
