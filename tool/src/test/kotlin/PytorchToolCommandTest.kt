package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
@Tag("slow")
class PytorchToolCommandTest {
  @TempDir
  lateinit var tmpDir: Path

  private val capture = OutputCapture()
  private val processes = mutableListOf<IFedProcess>()

  private fun tracked(p: IFedProcess): IFedProcess {
    processes.add(p)
    return p
  }

  @AfterEach
  fun tearDown() {
    processes.reversed().forEach { it.close() }
    processes.clear()
    capture.close()
  }

  @Test
  fun `pytorch new, test, run, view`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    ifed("task pytorch $taskDir")

    ifed("task play $taskDir")

    ifed("task run $taskDir --server simulation")
    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFile = runDir.resolve("result").listFiles()?.first { it.name.endsWith(".state") }!!
    assertTrue(stateFile.length() > 0)
  }

  @Test
  fun `pytorch print trace works in forward (TorchScript via C++ subprocess)`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    ifed("task pytorch $taskDir")

    // Two prints cover plain (non-JSON filter) and '#'-prefixed (legacy convention).
    // Server callbacks aren't asserted here: in-process CPython writes to OS FD 1
    // directly, bypassing the System.setOut capture used in this test.
    val planFile = taskDir.resolve("plan.py").toFile()
    planFile.writeText(
      planFile.readText()
        .replace(
          "def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:",
          "def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:\n" +
            "    print(\"user-trace-forward-plain\")\n" +
            "    print(\"#user-trace-forward-hash\")"
        )
    )

    val out = ifed("task run $taskDir --server simulation").output()
    assertContains(out, "user-trace-forward-plain", message = "plain forward() trace must appear; output: $out")
    assertContains(out, "#user-trace-forward-hash", message = "#-prefixed forward() trace must appear; output: $out")
    assertFalse(out.contains("\"severity\""), "logback JSON must not leak to user terminal; output: $out")
  }

  @Test
  fun `pytorch server, new, data, agent, run`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    val store = tmpDir.resolve("store").apply { toFile().mkdirs() }

    ifed("task pytorch $taskDir")
    val specFile = tmpDir.resolve("iris.yaml").toFile().also {
      it.writeText(
        """
        name: Iris
        schema:
          sepal_length: float32
          sepal_width: float32
          petal_length: float32
          petal_width: float32
          species: int64
        values:
          - { sepal_length: 5.1, sepal_width: 3.5, petal_length: 1.4, petal_width: 0.2, species: 0 }
          - { sepal_length: 7.0, sepal_width: 3.2, petal_length: 4.7, petal_width: 1.4, species: 1 }
        """.trimIndent()
      )
    }

    ifed("data store ${specFile.absolutePath} -s $store --force")
    capture.clear()
    val server = ifed("server", join = false, capture = capture).also {
      tracked(it)
      // Server startup includes a cold executor-venv `uv sync`, which can take ~30s.
      it.awaitOutput("Server running at", timeoutMs = 120_000)
    }
    val port = Regex("http://localhost:(\\d+)").find(server.output())!!.groupValues[1]
    val agent1Capture = OutputCapture()
    val agent2Capture = OutputCapture()
    ifed("agent $store --server http://localhost:$port", join = false, capture = agent1Capture).also {
      tracked(it)
      it.awaitOutput("Agent started", timeoutMs = 60_000)
    }
    ifed("agent $store --server http://localhost:$port", join = false, capture = agent2Capture).also {
      tracked(it)
      it.awaitOutput("Agent started", timeoutMs = 60_000)
    }

    ifed("task run --server http://localhost:$port $taskDir --plain", join = false, capture = capture).also {
      it.awaitOutput("Result:", timeoutMs = 120_000)
      it.join()
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFiles = runDir.resolve("result").listFiles()?.filter { it.name.endsWith(".state") } ?: emptyList()
    assertTrue(stateFiles.isNotEmpty())
    val stateFile = stateFiles.first()
    assertTrue(stateFile.length() > 0)
  }

  @Test
  @Timeout(value = 5, unit = TimeUnit.MINUTES)
  fun `task run runs export and drops the raw result-state once converted`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    ifed("task pytorch $taskDir")

    // Module-level export() writing a sentinel from the final ServerState.
    taskDir.resolve("plan.py").toFile().appendText(
      "\n\n" +
        """
        def export(state, dir):
            import json, os
            with open(os.path.join(str(dir), "exported.json"), "w") as f:
                json.dump({"round": int(state.round)}, f)
        """.trimIndent() + "\n"
    )

    val resultDir = tmpDir.resolve("run-result")
    ifed("task run $taskDir --server simulation --output $resultDir")

    assertTrue(resultDir.resolve("exported.json").exists(), "export() output must land in --output dir")
    assertFalse(resultDir.resolve("result.state").exists(), "raw result.state must be removed once export() converted it")
  }

  @Test
  fun `pytorch Dataset API - compile fails when Dataset class is missing from model`() = runTest {
    val taskDir = tmpDir.resolve("pt-nomodel")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
from ifed import Dataset, Float, FederateConfig, Flow, Optimizer

class Data(Dataset):
    x = Float()
    y = Float()

# No nn.Module subclass defined — compile_plan.py must raise ValueError
def test():
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("pt-nomodel-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.compile()
      throw AssertionError("Expected compilation to fail when no nn.Module is defined")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(msg.isNotEmpty(), "Exception must carry an error message")
    }
  }

  @Test
  fun `pytorch Dataset API - compile succeeds for multidim field Dataset model`() = runTest {
    val taskDir = tmpDir.resolve("pt-shape-multidim")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class MyData(Dataset):
  features = Float(4)
  label = Integer()


class Model(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
    self.fc = nn.Linear(4, 3)

  def source(self, data: MyData) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc(data['features'])

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return F.cross_entropy(output, data['label'].long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})


def init(dir) -> ServerState:
  return ServerState(model_params=None, round=0)

def prepare(s: ServerState):
  return AgentState(params=s.model_params, metrics={}), InterState(round=s.round)

def aggregate(states: list[AgentState]) -> AggrState:
  return AggrState(
    params={k: torch.stack([s.params[k] for s in states]).mean(0) for k in states[0].params},
    metrics={},
  )

def finalize(a: AggrState, i: InterState) -> ServerState:
  return ServerState(model_params=dict(a.params), round=i.round + 1)

def test():
  pass
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("pt-shape-multidim-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    plan.compile()
  }

  @Test
  fun `pytorch Dataset API - compile succeeds for scalar fields Dataset model`() = runTest {
    val taskDir = tmpDir.resolve("pt-shape-scalars")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class MyData(Dataset):
  x0 = Float()
  x1 = Float()
  x2 = Float()
  x3 = Float()
  label = Integer()


class Model(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
    self.fc = nn.Linear(4, 3)

  def source(self, data: MyData) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.stack([data['x0'], data['x1'], data['x2'], data['x3']], dim=1)
    return self.fc(x)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return F.cross_entropy(output, data['label'].long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})


def init(dir) -> ServerState:
  return ServerState(model_params=None, round=0)

def prepare(s: ServerState):
  return AgentState(params=s.model_params, metrics={}), InterState(round=s.round)

def aggregate(states: list[AgentState]) -> AggrState:
  return AggrState(
    params={k: torch.stack([s.params[k] for s in states]).mean(0) for k in states[0].params},
    metrics={},
  )

def finalize(a: AggrState, i: InterState) -> ServerState:
  return ServerState(model_params=dict(a.params), round=i.round + 1)

def test():
  pass
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("pt-shape-scalars-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    plan.compile()
  }

}
