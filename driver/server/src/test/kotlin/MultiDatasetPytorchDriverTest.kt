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
import org.jetbrains.ifed.assigner.service.AssignerContext
import org.jetbrains.ifed.assigner.service.AssignerService
import org.jetbrains.ifed.common.serialize.durationModule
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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertNotNull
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
class MultiDatasetPytorchDriverTest {
  companion object {
    private val log = LoggerFactory.getLogger(MultiDatasetPytorchDriverTest::class.java)

    private val MULTI_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import NewType, Optional
from ifed import field, FederateConfig, Loss, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


@dataclass
class ServerState:
  model_params: dict[str, torch.Tensor]
  round: int


@dataclass
class InterState:
  round: int


@dataclass
class FeaturesRecord:
  x0: torch.Tensor = field()
  x1: torch.Tensor = field()
  y: float = field()


@dataclass
class ExtraRecord:
  e0: torch.Tensor = field()
  e1: torch.Tensor = field()


class MultiDatasetModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.linear = nn.Linear(4, 1)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.linear(x)


def init() -> ServerState:
  return ServerState(model_params=dict(MultiDatasetModel().state_dict()), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(server_state.model_params), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in agent_states]).mean(0) for k in agent_states[0]})


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)


def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[FeaturesRecord.x0, FeaturesRecord.x1, ExtraRecord.e0, ExtraRecord.e1],
    target=FeaturesRecord.y,
    loss=Loss.MSE(),
    optimizer=Optimizer.Sgd(lr=0.01),
    local_epochs=1,
    batch_size=4,
  )


def test():
  from ifed import federate
  server_state = init()
  agent_state, inter_state = prepare(server_state)
  config = federate_config()
  features_data = [
    FeaturesRecord(x0=torch.tensor(1.0), x1=torch.tensor(2.0), y=3.0),
    FeaturesRecord(x0=torch.tensor(4.0), x1=torch.tensor(5.0), y=9.0),
    FeaturesRecord(x0=torch.tensor(0.5), x1=torch.tensor(1.5), y=2.0),
    FeaturesRecord(x0=torch.tensor(2.0), x1=torch.tensor(3.0), y=5.0),
  ]
  extra_data = [
    ExtraRecord(e0=torch.tensor(0.1), e1=torch.tensor(0.2)),
    ExtraRecord(e0=torch.tensor(0.3), e1=torch.tensor(0.4)),
    ExtraRecord(e0=torch.tensor(0.5), e1=torch.tensor(0.6)),
    ExtraRecord(e0=torch.tensor(0.7), e1=torch.tensor(0.8)),
  ]
  result = federate(MultiDatasetModel, agent_state, config, Features=features_data, Extra=extra_data)
  aggr = aggregate([result, result])
  final = finalize(aggr, inter_state)
  print(f"finalize() => round={final.round}")


if __name__ == "__main__":
  test()
""".trimIndent()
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
        dependencies = FederatedTestBase.stubDependencyConfig(tempDir),
      )
    ).also { it.start() }

    agents = runAgents("pytorch/agents-multi")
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
  fun `multi-dataset pytorch federated task end to end`() = runTest(timeout = 10.minutes) {
    val taskDir = Files.createDirectories(tempDir.resolve("task-multi"))
    taskDir.resolve("plan.py").toFile().writeText(MULTI_DATASET_PLAN_PY)

    val compileTmpDir = Files.createDirectories(tempDir.resolve("compile-tmp-multi"))
    val plan = PytorchTaskPlan(taskDir, compileTmpDir)
    val planArtifacts = plan.serialize()
    log.info("Compiled multi-dataset pytorch plan: server={}, agent={}", planArtifacts.serverPlan, planArtifacts.agentPlan)

    val client = DriverClient("http://localhost:${driver.port()}")
    val task = readTaskSpec("pytorch/task-pytorch-multi.json").let {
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
    log.info("Created multi-dataset pytorch task: {}", status.taskId)

    while (!status.isFinished()) {
      delay(200)
      status = client.getTaskStatus(status.taskId)
      log.debug("Task status: finished={}, error={}", status.isFinished(), status.error)
    }

    assertEquals(null, status.error, "Multi-dataset task should complete without error: ${status.error}")
    assertNotNull(status.result)
    log.info("Multi-dataset pytorch task completed successfully")
  }

  @Test
  fun `multi-dataset pytorch task with mixed-size datasets completes successfully`() = runTest(timeout = 10.minutes) {
    val agents2 = runAgents("pytorch/agents-mixed")
    try {
      val taskDir = Files.createDirectories(tempDir.resolve("task-mixed"))
      taskDir.resolve("plan.py").toFile().writeText(MULTI_DATASET_PLAN_PY)

      val compileTmpDir = Files.createDirectories(tempDir.resolve("compile-tmp-mixed"))
      val plan = PytorchTaskPlan(taskDir, compileTmpDir)
      val planArtifacts = plan.serialize()
      log.info("Compiled mixed-size pytorch plan: server={}, agent={}", planArtifacts.serverPlan, planArtifacts.agentPlan)

      val client = DriverClient("http://localhost:${driver.port()}")
      val task = readTaskSpec("pytorch/task-pytorch-mixed.json").let {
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
      log.info("Created mixed-size pytorch task: {}", status.taskId)

      while (!status.isFinished()) {
        delay(200)
        status = client.getTaskStatus(status.taskId)
        log.debug("Mixed-size task status: finished={}, error={}", status.isFinished(), status.error)
      }

      assertEquals(null, status.error, "Mixed-size dataset task should complete without error: ${status.error}")
      assertNotNull(status.result)
      log.info("Mixed-size dataset pytorch task completed successfully")
    } finally {
      agents2.stop()
      agents2.wait()
    }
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

  private suspend fun runAgents(agentsResourcePath: String): AgentHiveControl {
    val populationDir = resource(agentsResourcePath)
    val assignerEndpoint = "http://localhost:${assigner.port()}"
    return AgentHiveControl().apply {
      val agents = prepareRuntimes(serverEndpoint = assignerEndpoint, agentsDir = populationDir, tmpDir = tempDir)
      runAll(agents)
    }
  }
}
