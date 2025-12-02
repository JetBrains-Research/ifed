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
import org.jetbrains.ifed.assigner.core.FederatedProtocolV1Context
import org.jetbrains.ifed.assigner.core.FederatedProtocolV2Context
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
import org.junit.jupiter.api.io.TempDir
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.io.File
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration

@Testcontainers
class DriverTest {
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
        protocolV1 = FederatedProtocolV1Context(
          agentCallbackEndpoint = "http://localhost:55505",
          storageMirrorAgent = gcs.endpoint,
        ),
        protocolV2 = FederatedProtocolV2Context(
          assignRequestTimeout = Duration.ofSeconds(1),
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
    val plan = resourceBytes("input/task/plan.pb").let { storage.write("source/plan.pb", it) }
    val init = resourceBytes("input/task/init.ckpt").let { storage.write("source/init.ckpt", it) }
    val task = readTaskSpec("input/task/task.json").let {
      it.copy(
        computation = it.computation.copy(serverPlan = plan, sourceCheckpoint = init),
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
    assertEquals(status.error, null)
    assertNotNull(status.result)

    val actual = storage.read(status.result!!.targetCheckpoint)
    val expected = resourceBytes("output/result.ckpt")
    File("/tmp/ifed-expected").writeBytes(actual.toByteArray())
    assertEquals(actual.decodeToString(), expected.decodeToString())
  }

  suspend fun runAgents(): AgentHiveControl {
    val agentPath = cacheDir.resolve("agent")
    val populationDir = resource("input/agent-hive")
    val assignerPort = assigner.port()
    val assignerEndpoint = "http://localhost:$assignerPort"
    return AgentHiveControl().apply {
      downloadBinary("0.0.14", cacheDir.resolve("agent"))
      val agents = prepareRuntimes(
        serverEndpoint = assignerEndpoint,
        populationDir = populationDir,
        agentPath = agentPath,
        tmpDir = tempDir
      )

      runAll(agents)
    }
  }
}

/*
contributed_task_names: "67ef5740-b025-4755-b8d5-ebfb9b1554cc"
contributed_task_names: "67ef5740-b025-4755-b8d5-ebfb9b1554cc"
contributed_task_names: "67ef5740-b025-4755-b8d5-ebfb9b1554cc"

 */
