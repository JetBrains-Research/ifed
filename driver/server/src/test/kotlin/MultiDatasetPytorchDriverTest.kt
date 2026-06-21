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
@Tag("docker")
class MultiDatasetPytorchDriverTest {
  companion object {
    private val log = LoggerFactory.getLogger(MultiDatasetPytorchDriverTest::class.java)

    private val MULTI_DATASET_PLAN_PY = """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class Features(Dataset):
  x0 = Float()
  x1 = Float()
  y = Float()


class Extra(Dataset):
  e0 = Float()
  e1 = Float()


class MultiDatasetModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=4,
    )
    self.linear = nn.Linear(4, 1)

  def source(self, features: Features, extra: Extra) -> Dict[str, torch.Tensor]:
    d = features.tensors()
    d.update(extra.tensors())
    return d

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.stack([data['x0'], data['x1'], data['e0'], data['e1']], dim=1)
    return self.linear(x)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return F.mse_loss(output.squeeze(), data['y'].float())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})


def init(dir) -> ServerState:
  return ServerState(model_params=None, round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


def test():
  from ifed_player import play

  def make_data():
    features_data = [
      {"x0": torch.tensor(1.0), "x1": torch.tensor(2.0), "y": torch.tensor(3.0)},
      {"x0": torch.tensor(4.0), "x1": torch.tensor(5.0), "y": torch.tensor(9.0)},
      {"x0": torch.tensor(0.5), "x1": torch.tensor(1.5), "y": torch.tensor(2.0)},
      {"x0": torch.tensor(2.0), "x1": torch.tensor(3.0), "y": torch.tensor(5.0)},
    ]
    extra_data = [
      {"e0": torch.tensor(0.1), "e1": torch.tensor(0.2)},
      {"e0": torch.tensor(0.3), "e1": torch.tensor(0.4)},
      {"e0": torch.tensor(0.5), "e1": torch.tensor(0.6)},
      {"e0": torch.tensor(0.7), "e1": torch.tensor(0.8)},
    ]
    return features_data, extra_data

  features1, extra1 = make_data()
  features2, extra2 = make_data()

  play(__file__, datasets=[
    {"Features": features1, "Extra": extra1},
    {"Features": features2, "Extra": extra2},
  ])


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
        sandbox = TestPytorchSandboxConfig.create(venvDir),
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
    val planArtifacts = plan.compile()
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
      val planArtifacts = plan.compile()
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

  private suspend fun runAgents(agentsResourcePath: String): AgentHiveControl {
    val populationDir = resource(agentsResourcePath)
    val assignerEndpoint = "http://localhost:${assigner.port()}"
    return AgentHiveControl().apply {
      val agents = prepareRuntimes(serverEndpoint = assignerEndpoint, agentsDir = populationDir, tmpDir = tempDir)
      runAll(agents)
    }
  }
}
