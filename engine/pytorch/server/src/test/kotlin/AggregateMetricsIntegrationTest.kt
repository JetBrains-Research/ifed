package org.jetbrains.ifed.engine.pytorch.server

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.InitEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@Tag("pytorch")
class AggregateMetricsIntegrationTest {
  companion object {
    val venvDir: Path = Path.of(requireNotNull(System.getProperty("pytorch.test.venv")))

    @JvmStatic
    @BeforeAll
    fun setup() = runTest {
      val runtime = PythonRuntimeProbe.probe(venvDir)
      PytorchServerBridge.pythonHome = runtime.basePrefix.toString()
      PytorchServerBridge.setup(libpythonPath = runtime.libpython.toString())
    }
  }

  private fun engine() = PytorchServerEngine(venvDir)

  private fun createMinimalPtplan(planDir: Path, serverPyContent: String): Path {
    val planPath = planDir.resolve("plan.pt")
    ZipOutputStream(Files.newOutputStream(planPath)).use { zos ->
      zos.putNextEntry(ZipEntry("server.py"))
      zos.write(serverPyContent.toByteArray())
      zos.closeEntry()
      zos.putNextEntry(ZipEntry("env/pyproject.toml"))
      zos.write("[project]\nname = \"test\"\ndependencies = []\n".toByteArray())
      zos.closeEntry()
    }
    return planPath
  }

  private fun createMinimalAgentPlan(planDir: Path): Path {
    val modelPt = planDir.resolve("model.pt")
    val makeScript = planDir.resolve("_make_model.py")
    makeScript.toFile().writeText("""
import torch
import torch.nn as nn

class TinyModel(nn.Module):
    def __init__(self):
        super().__init__()
        self.fc = nn.Linear(2, 1)
    def forward(self, x):
        return self.fc(x)

torch.jit.save(torch.jit.script(TinyModel()), "${modelPt.toAbsolutePath()}")
""".trimIndent())
    val python = venvDir.resolve("bin/python").toString()
    val proc = ProcessBuilder(python, makeScript.toString()).redirectErrorStream(true).start()
    val out = proc.inputStream.bufferedReader().readText()
    check(proc.waitFor() == 0) { "model.pt creation failed: $out" }
    val agentPlanPath = planDir.resolve("agent.plan")
    ZipOutputStream(Files.newOutputStream(agentPlanPath)).use { zos ->
      zos.putNextEntry(ZipEntry("model.pt"))
      Files.newInputStream(modelPt).use { it.copyTo(zos) }
      zos.closeEntry()
    }
    return agentPlanPath
  }

  // Runs init+prepare to produce a real agent state file.
  private suspend fun prepareAgentState(engine: PytorchServerEngine, planPath: Path, planDir: Path): Path {
    val agentPlanPath = createMinimalAgentPlan(planDir)
    val serverStatePath = planDir.resolve("server.state")
    engine.init(InitEngineContext(
      planPath = planPath.toString(),
      serverStatePath = serverStatePath.toString(),
      agentPlanPath = agentPlanPath.toString(),
      taskId = "test-task",
    ))
    val agentStatePath = planDir.resolve("agent.state")
    val interStatePath = planDir.resolve("inter.state")
    engine.prepare(PrepareEngineContext(
      planPath = planPath.toString(),
      serverStatePath = serverStatePath.toString(),
      agentStatePath = agentStatePath.toString(),
      interStatePath = interStatePath.toString(),
      taskId = "test-task",
    ))
    return agentStatePath
  }

  private val basePlanPy = """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params

class AgentState(NamedTuple):
    params: Dict[str, torch.Tensor]
    metrics: Dict[str, float]

class AggrState(NamedTuple):
    params: Dict[str, torch.Tensor]

class ServerState(NamedTuple):
    model_params: Optional[Dict[str, torch.Tensor]]
    round: int

class InterState(NamedTuple):
    round: int

class Stub(Dataset):
    x = Float()

class TinyModel(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=1)
        self.fc = nn.Linear(2, 1)

    def source(self, stub: Stub) -> Dict[str, torch.Tensor]:
        return stub.tensors()

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data['x'].unsqueeze(-1))

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return output.sum()

    def load(self, state: AgentState) -> None:
        load_params(self, state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> ServerState:
    return ServerState(model_params=None, round=0)

def prepare(server_state: ServerState):
    params = server_state.model_params
    if params is None:
        params = dict(TinyModel().state_dict())
    return AgentState(params=dict(params), metrics={}), InterState(round=server_state.round)

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)
""".trimIndent()

  private val planWithPushMetrics = basePlanPy + "\n" + """
import ifed.server
from ifed.metrics import MetricsBundle

def aggregate(agent_states: list[AgentState]) -> AggrState:
    bundle = MetricsBundle(scalars={"loss_avg": 0.5, "accuracy_avg": 0.9}, histograms={"roc": [1.0, 2.0, 3.0]})
    ifed.server.push_metrics(bundle)
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
    )
""".trimIndent()

  private val planWithoutPushMetrics = basePlanPy + "\n" + """
def aggregate(agent_states: list[AgentState]) -> AggrState:
    return AggrState(
        params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
    )
""".trimIndent()

  private val planRaisesAfterPushMetrics = basePlanPy + "\n" + """
import ifed.server
from ifed.metrics import MetricsBundle

def aggregate(agent_states: list[AgentState]) -> AggrState:
    ifed.server.push_metrics(MetricsBundle(scalars={"loss_avg": 0.5}, histograms={}))
    raise ValueError("boom")
""".trimIndent()

  @Test
  fun `aggregate with push_metrics writes versioned envelope to sink file`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    val planPath = createMinimalPtplan(tempDir, planWithPushMetrics)
    val agentStatePath = prepareAgentState(engine, planPath, tempDir)
    val aggrStatePath = tempDir.resolve("aggr.state")
    val sinkPath = tempDir.resolve("metrics.json")

    engine.aggregate(AggregateEngineContext(
      planPath = planPath.toString(),
      agentStatePaths = listOf(agentStatePath.toString()),
      aggrStatePath = aggrStatePath.toString(),
      taskId = "test-task",
      metricsSinkPath = sinkPath.toString(),
    ))

    assertTrue(Files.isRegularFile(sinkPath), "sink file must exist after push_metrics")
    assertTrue(sinkPath.toFile().length() > 0L, "sink file must be non-empty")
    val mapper = jacksonObjectMapper()
    @Suppress("UNCHECKED_CAST")
    val envelope = mapper.readValue(sinkPath.toFile(), Map::class.java) as Map<String, Any?>
    assertEquals(1, envelope["schema"], "schema version must be 1")
    assertNotNull(envelope["scalars"], "scalars key must be present")
    assertNotNull(envelope["histograms"], "histograms key must be present")
    @Suppress("UNCHECKED_CAST")
    val scalars = envelope["scalars"] as Map<String, Any?>
    assertEquals(0.5, (scalars["loss_avg"] as Number).toDouble(), 1e-9)
    assertEquals(0.9, (scalars["accuracy_avg"] as Number).toDouble(), 1e-9)
    @Suppress("UNCHECKED_CAST")
    val histograms = envelope["histograms"] as Map<String, List<Any?>>
    assertEquals(listOf(1.0, 2.0, 3.0), (histograms["roc"] as List<Any?>).map { (it as Number).toDouble() })
  }

  @Test
  fun `aggregate without push_metrics leaves sink file empty`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    val planPath = createMinimalPtplan(tempDir, planWithoutPushMetrics)
    val agentStatePath = prepareAgentState(engine, planPath, tempDir)
    val aggrStatePath = tempDir.resolve("aggr.state")
    val sinkPath = tempDir.resolve("metrics.json")

    engine.aggregate(AggregateEngineContext(
      planPath = planPath.toString(),
      agentStatePaths = listOf(agentStatePath.toString()),
      aggrStatePath = aggrStatePath.toString(),
      taskId = "test-task",
      metricsSinkPath = sinkPath.toString(),
    ))

    val fileLength = sinkPath.toFile().length()
    assertEquals(0L, fileLength, "sink file must remain empty (or absent) when push_metrics is not called")
  }

  @Test
  fun `aggregate that raises after push_metrics writes no sink file`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    val planPath = createMinimalPtplan(tempDir, planRaisesAfterPushMetrics)
    val agentStatePath = prepareAgentState(engine, planPath, tempDir)
    val aggrStatePath = tempDir.resolve("aggr.state")
    val sinkPath = tempDir.resolve("metrics.json")

    assertFailsWith<Exception> {
      engine.aggregate(AggregateEngineContext(
        planPath = planPath.toString(),
        agentStatePaths = listOf(agentStatePath.toString()),
        aggrStatePath = aggrStatePath.toString(),
        taskId = "test-task",
        metricsSinkPath = sinkPath.toString(),
      ))
    }

    assertFalse(Files.exists(sinkPath), "sink file must not be written when the phase raises after push_metrics")
  }
}
