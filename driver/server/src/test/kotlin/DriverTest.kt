import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.protobuf.ProtoBuf
import org.jetbrains.ifed.agent.hive.AgentHiveControl
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorage
import org.jetbrains.ifed.artifactStorage.api.ArtifactStorageSpec
import org.jetbrains.ifed.artifactStorage.factory.createArtifactStorage
import org.jetbrains.ifed.artifactStorage.gcp.server.StorageEmulator
import org.jetbrains.ifed.assigner.core.AssignerCoreContext
import org.jetbrains.ifed.assigner.core.DependencyConfig
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.serialize.durationModule
import org.jetbrains.ifed.common.std.Platform
import org.jetbrains.ifed.common.worker.TlsContext
import org.jetbrains.ifed.driver.api.http.FederatedTask
import org.jetbrains.ifed.driver.api.http.isFinished
import org.jetbrains.ifed.driver.client.DriverClient
import org.jetbrains.ifed.driver.service.DriverContext
import org.jetbrains.ifed.driver.service.DriverService
import org.jetbrains.ifed.engine.factory.sandbox.server.SandboxServerEngineConfig
import org.jetbrains.ifed.engine.sandbox.isolation.api.IsolationConfig
import org.jetbrains.ifed.engine.sandbox.pool.WorkerPoolConfig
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
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration

@Serializable
data class ServerState(val totalCount: Int) {
  companion object {
    @OptIn(ExperimentalSerializationApi::class)
    fun load(bytes: ByteArray): ServerState = ProtoBuf.decodeFromByteArray(serializer(), bytes)
  }
}

@Testcontainers
class DriverTest {
  val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))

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
  lateinit var agents: AgentHiveControl

  val mapper: ObjectMapper = ObjectMapper()
    .registerKotlinModule()
    .registerModule(durationModule)
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, true)

  @OptIn(ExperimentalSerializationApi::class)
  @BeforeEach
  fun setUp() = runBlocking {
    val tlsContext = TlsContext(
      certPath = rootDir.resolve("temporal/certs/client.pem").toString(),
      keyPath = rootDir.resolve("temporal/certs/client.key").toString(),
      caPath = rootDir.resolve("temporal/certs/ca.cert").toString(),
      required = true
    )
    storage = gcs.storage()
    driver = DriverService(
      DriverContext(
        temporalEndpoint = temporal.endpoint,
        tls = tlsContext,
        storage = ArtifactStorageSpec.Gcs(
          bucketName = "test-bucket",
          projectId = "test-project",
          prefix = "",
          endpoint = gcs.endpoint
        )
      )
    ).also { it.start() }
    executor = ExecutorService(
      ExecutorContext(
        temporalEndpoint = temporal.endpoint,
        tmpDir = tempDir,
        tls = tlsContext,
        sandbox = SandboxServerEngineConfig(
          tffBatchSize = 1,
          pool = WorkerPoolConfig(
            workerCount = 1,
            idleTimeout = Duration.ofMinutes(10),
          ),
          isolation = IsolationConfig(
            memoryLimitMb = 512,
            cpuLimit = 1,
          ),
        ),
      )
    ).also { it.start() }
    assigner = AssignerService(
      AssignerContext(
        temporalEndpoint = temporal.endpoint,
        tls = tlsContext,
        coreContext = AssignerCoreContext(
          agentPollInterval = Duration.ofSeconds(1),
          contributionSizeLimitMb = 1,
          accessTtl = Duration.ofMinutes(15)
        ),
        dependencies = stubDependencyConfig(tempDir),
      )
    ).also { it.start() }

    agents = runAgents()
  }

  @AfterEach
  fun tearDown() = runBlocking {
    agents.stop()
    agents.wait()
    assigner.close()
    executor.close()
    driver.close()
  }

  fun resource(path: String): Path = Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
    "Resource not found: $path"
  }.toURI())

  fun readTaskSpec(path: String): FederatedTask = mapper.readValue(resource(path).toFile())

  @Test
  fun testEndToEnd() = runTest {
    val code = """
      data class ServerState(val totalCount: Int)
      data class AgentState(val localCount: Int)
      data class InterState(val interCount: Int)
      data class AggrState(val aggCount: Int)
      data class DataRecord(val count: Int)

      fun init(): ServerState = ServerState(0)
      fun prepare(serverState: ServerState) = (AgentState(0) to InterState(interCount = serverState.totalCount))
      fun federate(state: AgentState, data: Sequence<DataRecord>) = AgentState(state.localCount + data.sumOf { it.count })
      fun aggregate(agentStates: Sequence<AgentState>) = AggrState(agentStates.map { it.localCount }.sum())
      fun finalize(aggrState: AggrState, interState: InterState) = ServerState(aggrState.aggCount + interState.interCount)
    """

    val plan = compile(code, tempDir.toFile())
    val client = DriverClient("http://localhost:${driver.port()}")
    val task = readTaskSpec("input/task-kotlin.json").let {
      val response = client.getUploads(listOf("plan.pb"))
      val uploadStorage = createArtifactStorage(response.storage)
      val upload = response.uploads["plan.pb"]!!
      val ref = uploadStorage.upload(plan, upload.uploadUri).copy(path = upload.path)
      it.copy(
        computation = it.computation.copy(serverPlan = ref, agentPlan = ref)
      )
    }

    var status = client.createTask(task)
    while (!status.isFinished()) {
      delay(200)
      status = client.getTaskStatus(status.taskId)
    }

    assertEquals(null, status.error)
    assertNotNull(status.result)

    val resultStorage = createArtifactStorage(status.result!!.storage)
    val actual = ServerState.load(resultStorage.read(status.result!!.targetState).readBytes())
    assertEquals(2 * ((5 + 3 + 7) + (9 + 10 + 11)), actual.totalCount)
  }

  private fun stubDependencyConfig(tmpDir: Path): DependencyConfig {
    val np = Platform.native ?: error("Unsupported platform")
    val depsRoot = tmpDir.resolve("dep-storage")
    val version = "stub"
    val name = "pytorch-agent-bridge"

    // Create a stub tarball in filesystem storage
    val tarDir = depsRoot.resolve("deps/$name/$version")
    Files.createDirectories(tarDir)
    val tarPath = tarDir.resolve("${np.id}-cpu.tar.gz")
    createStubTarGz(tarPath)

    val checksum = computeSha256(tarPath)
    tarDir.resolve("${np.id}-cpu.tar.gz.sha256").toFile().writeText(checksum)

    return DependencyConfig(
      ArtifactStorageSpec.Fs(rootDir = depsRoot),
    )
  }

  private fun createStubTarGz(dest: Path) {
    org.jetbrains.ifed.common.std.TarGz.create(dest, mapOf("stub.txt" to "stub".toByteArray()))
  }

  private fun computeSha256(path: Path): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    val dis = java.security.DigestInputStream(Files.newInputStream(path), digest)
    dis.use { it.readBytes() }
    return digest.digest().toHexString()
  }

  suspend fun runAgents(): AgentHiveControl {
    val populationDir = resource("input")
    val assignerPort = assigner.port()
    val assignerEndpoint = "http://localhost:$assignerPort"
    return AgentHiveControl().apply {
      val agents = prepareRuntimes(serverEndpoint = assignerEndpoint, agentsDir = populationDir, tmpDir = tempDir)
      runAll(agents)
    }
  }
}
