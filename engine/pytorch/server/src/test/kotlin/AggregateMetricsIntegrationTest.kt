package org.jetbrains.ifed.engine.pytorch.server

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kotlinx.coroutines.test.runTest
import org.jetbrains.ifed.common.pyruntime.PythonRuntimeProbe
import org.jetbrains.ifed.engine.api.server.AggregateEngineContext
import org.jetbrains.ifed.engine.api.server.PrepareEngineContext
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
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

  // Return a native contribution for the prepared parameters.
  private suspend fun prepareAgentState(
    engine: PytorchServerEngine, plan: CompiledPlan.Artifacts, planDir: Path,
  ): Path {
    val planPath = plan.planZip
    val serverStatePath = planDir.resolve("server.state")
    CompiledPlan.seedServerState(plan, serverStatePath)
    val agentStatePath = planDir.resolve("agent.state")
    val interStatePath = planDir.resolve("inter.state")
    engine.prepare(PrepareEngineContext(
      planPath = planPath.toString(),
      serverStatePath = serverStatePath.toString(),
      agentStatePath = agentStatePath.toString(),
      interStatePath = interStatePath.toString(),
      taskId = "test-task",
    ))
    return CompiledPlan.echoAgentParameters(venvDir, agentStatePath)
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
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params(), metrics={"_": 0.0})

def init() -> ServerState:
    return ServerState(model_params=dict(TinyModel().state_dict()), round=0)

def prepare(server_state: ServerState):
    params = server_state.model_params
    return AgentState(params=dict(params), metrics={}), InterState(round=server_state.round)

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)
""".trimIndent()

  private val planWithPushMetrics = basePlanPy + "\n" + """
from ifed.server import push_metrics
from ifed.metrics import MetricsBundle

def aggregate(agent_states: list[AgentState]) -> AggrState:
    bundle = MetricsBundle(scalars={"loss_avg": 0.5, "accuracy_avg": 0.9}, histograms={"roc": [1.0, 2.0, 3.0]})
    push_metrics(bundle)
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
from ifed.server import push_metrics
from ifed.metrics import MetricsBundle

def aggregate(agent_states: list[AgentState]) -> AggrState:
    push_metrics(MetricsBundle(scalars={"loss_avg": 0.5}, histograms={}))
    raise ValueError("boom")
""".trimIndent()

  @Test
  fun `aggregate with push_metrics writes versioned envelope to sink file`(@TempDir tempDir: Path) = runTest {
    val engine = engine()
    val plan = CompiledPlan.compile(venvDir, tempDir, mapOf("plan.py" to planWithPushMetrics))
    val planPath = plan.planZip
    val agentStatePath = prepareAgentState(engine, plan, tempDir)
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
    val plan = CompiledPlan.compile(venvDir, tempDir, mapOf("plan.py" to planWithoutPushMetrics))
    val planPath = plan.planZip
    val agentStatePath = prepareAgentState(engine, plan, tempDir)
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
    val plan = CompiledPlan.compile(venvDir, tempDir, mapOf("plan.py" to planRaisesAfterPushMetrics))
    val planPath = plan.planZip
    val agentStatePath = prepareAgentState(engine, plan, tempDir)
    val aggrStatePath = tempDir.resolve("aggr.state")
    val sinkPath = tempDir.resolve("metrics.json")

    val error = assertFailsWith<RuntimeException> {
      engine.aggregate(AggregateEngineContext(
        planPath = planPath.toString(),
        agentStatePaths = listOf(agentStatePath.toString()),
        aggrStatePath = aggrStatePath.toString(),
        taskId = "test-task",
        metricsSinkPath = sinkPath.toString(),
      ))
    }

    assertTrue(error.message?.contains("ValueError: boom") == true, error.message)
    assertFalse(Files.exists(sinkPath), "sink file must not be written when the phase raises after push_metrics")
  }
}
