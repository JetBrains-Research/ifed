import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.fasterxml.jackson.module.kotlin.registerKotlinModule
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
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
import org.jetbrains.ifed.tool.PytorchTaskPlan
import org.junit.jupiter.api.*
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.testcontainers.junit.jupiter.Container
import org.testcontainers.junit.jupiter.Testcontainers
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Duration
import kotlin.time.Duration.Companion.minutes

@Testcontainers
@Tag("pytorch")
class PytorchDriverTest {
  companion object {
    private val log = LoggerFactory.getLogger(PytorchDriverTest::class.java)
  }

  val rootDir: Path = Path.of(requireNotNull(System.getProperty("projectDir")))
  val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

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

  @BeforeEach
  fun setUp() = runBlocking {
    val tlsContext = TlsContext(
      certPath = rootDir.resolve("temporal/certs/client.pem").toString(),
      keyPath = rootDir.resolve("temporal/certs/client.key").toString(),
      caPath = rootDir.resolve("temporal/certs/ca.cert").toString(),
      required = true,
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
          endpoint = gcs.endpoint,
        ),
      )
    ).also { it.start() }
    executor = ExecutorService(
      ExecutorContext(
        temporalEndpoint = temporal.endpoint,
        tmpDir = tempDir,
        tls = tlsContext,
        sandbox = SandboxServerEngineConfig(
          tffBatchSize = 1,
          venvDir = venvDir.toString(),
          pool = WorkerPoolConfig(
            workerCount = 1,
            idleTimeout = Duration.ofMinutes(10),
          ),
          isolation = IsolationConfig(
            memoryLimitMb = 1024,
            cpuLimit = 2,
            readablePaths = pythonReadablePaths(venvDir),
          ),
        ),
      )
    ).also { it.start() }
    assigner = AssignerService(
      AssignerContext(
        temporalEndpoint = temporal.endpoint,
        tls = tlsContext,
        coreContext = AssignerCoreContext(
          longPollTimeout = Duration.ofSeconds(55),
          pollerInterval = Duration.ofMillis(500),
          contributionSizeLimitMb = 1,
          accessTtl = Duration.ofMinutes(15),
        ),
        dependencies = stubDependencyConfig(tempDir),
      )
    ).also { it.start() }

    agents = runAgents()
  }

  @AfterEach
  fun tearDown() = runBlocking {
    if (::agents.isInitialized) {
      agents.stop()
      agents.wait()
    }
    if (::assigner.isInitialized) assigner.close()
    if (::executor.isInitialized) executor.close()
    if (::driver.isInitialized) driver.close()
  }

  fun resource(path: String): Path = Paths.get(requireNotNull(javaClass.classLoader.getResource(path)) {
    "Resource not found: $path"
  }.toURI())

  fun readTaskSpec(path: String): FederatedTask = mapper.readValue(resource(path).toFile())

  @Test
  fun `pytorch federated task end to end`() = runTest(timeout = 10.minutes) {
    // Template and compile the pytorch plan
    val taskDir = Files.createDirectories(tempDir.resolve("task"))
    val compileTmpDir = Files.createDirectories(tempDir.resolve("compile-tmp"))
    val plan = PytorchTaskPlan(taskDir, compileTmpDir)
    plan.template()
    val planArtifacts = plan.serialize()
    log.info("Compiled pytorch plan: server={}, agent={}", planArtifacts.serverPlan, planArtifacts.agentPlan)

    // Upload plans and create a task
    val client = DriverClient("http://localhost:${driver.port()}")
    val task = readTaskSpec("pytorch/task-pytorch.json").let {
      val response = client.getUploads(listOf("server_plan.pt", "agent_plan.pt"))
      val uploadStorage = createArtifactStorage(response.storage)
      val serverUpload = response.uploads["server_plan.pt"]!!
      val serverRef =
        uploadStorage.upload(planArtifacts.serverPlan, serverUpload.uploadUri).copy(path = serverUpload.path)
      val agentUpload = response.uploads["agent_plan.pt"]!!
      val agentRef = uploadStorage.upload(planArtifacts.agentPlan, agentUpload.uploadUri).copy(path = agentUpload.path)
      it.copy(
        computation = it.computation.copy(
          serverPlan = serverRef,
          agentPlan = agentRef,
        ),
      )
    }

    var status = client.createTask(task)
    log.info("Created pytorch task: {}", status.taskId)

    while (!status.isFinished()) {
      delay(200)
      status = client.getTaskStatus(status.taskId)
      log.debug("Task status: finished={}, error={}", status.isFinished(), status.error)
    }

    assertEquals(null, status.error, "Task should complete without error: ${status.error}")
    assertNotNull(status.result)
    log.info("Pytorch task completed successfully")
  }

  private fun pythonReadablePaths(venvDir: Path): List<Path> {
    val paths = mutableListOf(venvDir)
    try {
      val process = ProcessBuilder(
        venvDir.resolve("bin/python3").toString(),
        "-c", "import sys; print(sys.base_prefix)",
      ).redirectErrorStream(true).start()
      val prefix = process.inputStream.bufferedReader().readText().trim()
      if (process.waitFor() == 0 && prefix.isNotEmpty()) {
        paths.add(Path.of(prefix))
      }
    } catch (_: Exception) {
    }
    return paths
  }

  private fun stubDependencyConfig(tmpDir: Path): DependencyConfig {
    val np = Platform.native ?: error("Unsupported platform")
    val depsRoot = tmpDir.resolve("dep-storage")
    val version = "stub"
    val name = "pytorch-agent-bridge"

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
    val populationDir = resource("pytorch/agents")
    val assignerPort = assigner.port()
    val assignerEndpoint = "http://localhost:$assignerPort"
    return AgentHiveControl().apply {
      val agents = prepareRuntimes(serverEndpoint = assignerEndpoint, agentsDir = populationDir, tmpDir = tempDir)
      runAll(agents)
    }
  }
}
