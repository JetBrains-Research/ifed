package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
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
  @Tag("big")
  fun `pytorch new, test, run, view`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    val depsDir = createLocalDeps(tmpDir.resolve("deps"))
    ifed("task pytorch $taskDir")

    ifed("task test $taskDir")

    ifed("task run --deps-dir $depsDir $taskDir")
    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFile = runDir.listFiles()?.first { it.name.endsWith(".state") }!!
    assertTrue(stateFile.length() > 0)
  }

  @Test
  @Tag("big")
  fun `pytorch print trace works in forward (TorchScript via C++ subprocess)`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    val depsDir = createLocalDeps(tmpDir.resolve("deps"))
    ifed("task pytorch $taskDir")

    // Two prints cover plain (non-JSON filter) and '#'-prefixed (legacy convention).
    // Server callbacks aren't asserted here: in-process CPython writes to OS FD 1
    // directly, bypassing the System.setOut capture used in this test.
    val planFile = taskDir.resolve("plan.py").toFile()
    planFile.writeText(
      planFile.readText()
        .replace(
          "def forward(self, data: Iris) -> torch.Tensor:",
          "def forward(self, data: Iris) -> torch.Tensor:\n" +
            "    print(\"user-trace-forward-plain\")\n" +
            "    print(\"#user-trace-forward-hash\")"
        )
    )

    val out = ifed("task run --deps-dir $depsDir $taskDir").output()
    assertContains(out, "user-trace-forward-plain", message = "plain forward() trace must appear; output: $out")
    assertContains(out, "#user-trace-forward-hash", message = "#-prefixed forward() trace must appear; output: $out")
    assertFalse(out.contains("\"severity\""), "logback JSON must not leak to user terminal; output: $out")
  }

  @Test
  @Tag("big")
  fun `pytorch server, new, data, agent, run, view`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    val depsDir = createLocalDeps(tmpDir.resolve("deps"))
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
    val server = ifed("server --deps-dir $depsDir", join = false, capture = capture).also {
      tracked(it)
      it.awaitOutput("Server running at")
    }
    val port = Regex("http://localhost:(\\d+)").find(server.output())!!.groupValues[1]
    val agent1Capture = OutputCapture()
    val agent2Capture = OutputCapture()
    ifed("agent http://localhost:$port $store", join = false, capture = agent1Capture).also {
      tracked(it)
      it.awaitOutput("Agent started", timeoutMs = 60_000)
    }
    ifed("agent http://localhost:$port $store", join = false, capture = agent2Capture).also {
      tracked(it)
      it.awaitOutput("Agent started", timeoutMs = 60_000)
    }

    ifed("task run --server http://localhost:$port $taskDir --plain", join = false, capture = capture).also {
      it.awaitOutput("Result:", timeoutMs = 120_000)
      it.join()
    }

    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFiles = runDir.listFiles()?.filter { it.name.endsWith(".state") } ?: emptyList()
    assertTrue(stateFiles.isNotEmpty())
    val stateFile = stateFiles.first()
    assertTrue(stateFile.length() > 0)

    ifed("task view $taskDir ${stateFile.absolutePath}").also {
      val output = it.output()
      assertTrue(output.contains("fc1.weight"), "View should contain tensor name fc1.weight")
      assertTrue(output.contains("dict[str, Tensor]"), "View should label the params dict")
    }
  }

  @Test
  @Tag("big")
  fun `pytorch transformer dataset with state - test and run`() {
    val taskDir = tmpDir.resolve("pt-transformer")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, field, state, FederateConfig, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int


class InterState(NamedTuple):
  round: int


class Raw(Dataset):
  x0 = field(float)
  x1 = field(float)
  y = field(float)


class Transformed(Dataset):
  feature = field(float)
  target = field(float)
  accepted = state(int)

  def make(self, record: Raw.Record) -> "Optional[Transformed.Record]":
    self.accepted += 1
    return Transformed.Record(
      feature=record.x0 + record.x1,
      target=record.y,
    )


class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 1)

  def forward(self, data: Transformed) -> torch.Tensor:
    return self.fc(data.feature.unsqueeze(-1)).squeeze(-1)

  def loss(self, output: torch.Tensor, data: Transformed) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output.squeeze(), data.target.float())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=4,
    )


def init(model: SimpleModel) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState):
  return AgentState(params=dict(server_state.model_params), metrics={}), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)


def test():
  from ifed import federate
  server_state = init(SimpleModel())
  agent_state, inter_state = prepare(server_state)
  dataset = [
    Transformed.Record(feature=torch.tensor(1.0), target=torch.tensor(2.0)) for _ in range(4)
  ]
  result = federate(SimpleModel, agent_state, Transformed=dataset)
  aggr = aggregate([result, result])
  final = finalize(aggr, inter_state)
  print(f"finalize() => round={final.round}")


if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    taskDir.resolve("simulation.yaml").toFile().writeText(
      """
- datasets:
    - name: Raw
      schema: { x0: float32, x1: float32, y: float32 }
      values:
        - { x0: 1.0, x1: 2.0, y: 3.0 }
        - { x0: 4.0, x1: 5.0, y: 9.0 }
  split: true
  instances: 2
      """.trimIndent()
    )

    ifed("task test $taskDir")

    val planBundle = tmpDir.resolve("pt-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    val artifacts = plan.serialize()
    val zip = java.util.zip.ZipFile(artifacts.agentPlan.toFile())
    val builderEntry = zip.getEntry("builders/Transformed.pt")
    assertTrue(builderEntry != null, "Agent plan must contain builders/Transformed.pt")
    assertTrue(builderEntry.size > 0, "Builder .pt must not be empty")
    zip.close()
  }

  @Test
  @Tag("big")
  fun `pytorch Dataset API - compile fails when Dataset class is missing from model`() {
    val taskDir = tmpDir.resolve("pt-nomodel")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
from ifed import Dataset, field, FederateConfig, Flow, Optimizer

class Data(Dataset):
    x = field(float)
    y = field(float)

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
      plan.serialize()
      throw AssertionError("Expected compilation to fail when no nn.Module is defined")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertTrue(msg.isNotEmpty(), "Exception must carry an error message")
    }
  }

  @Test
  @Tag("big")
  fun `pytorch Dataset API - compile succeeds for multidim field Dataset model`() {
    val taskDir = tmpDir.resolve("pt-shape-multidim")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int


class InterState(NamedTuple):
  round: int


class MyData(Dataset):
  features = field(float, size=4)
  label = field(int)


class Model(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(4, 3)

  def forward(self, data: MyData) -> torch.Tensor:
    return self.fc(data["features"])

  def loss(self, output: torch.Tensor, data: MyData) -> torch.Tensor:
    return F.cross_entropy(output, data["label"].long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))


def init(model: Model) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)

def prepare(s: ServerState):
  return AgentState(params=dict(s.model_params), metrics={}), InterState(round=s.round)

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
    plan.serialize()
  }

  @Test
  @Tag("big")
  fun `pytorch Dataset API - compile succeeds for scalar fields Dataset model`() {
    val taskDir = tmpDir.resolve("pt-shape-scalars")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import Dict, NamedTuple
from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int


class InterState(NamedTuple):
  round: int


class MyData(Dataset):
  x0 = field(float)
  x1 = field(float)
  x2 = field(float)
  x3 = field(float)
  label = field(int)


class Model(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(4, 3)

  def forward(self, data: MyData) -> torch.Tensor:
    x = torch.stack([data["x0"], data["x1"], data["x2"], data["x3"]], dim=1)
    return self.fc(x)

  def loss(self, output: torch.Tensor, data: MyData) -> torch.Tensor:
    return F.cross_entropy(output, data["label"].long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))


def init(model: Model) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)

def prepare(s: ServerState):
  return AgentState(params=dict(s.model_params), metrics={}), InterState(round=s.round)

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
    plan.serialize()
  }

  @Test
  @Tag("big")
  fun `pytorch generator dataset with state - test`() {
    val taskDir = tmpDir.resolve("pt-generator")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, field, state, FederateConfig, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int


class InterState(NamedTuple):
  round: int


class Synthetic(Dataset):
  x = field(float)
  y = field(float)
  counter = state(int)
  limit = state(int)

  def make(self) -> "Optional[Synthetic.Record]":
    if self.counter >= 10:
      return None
    self.counter += 1
    return Synthetic.Record(
      x=torch.randn(1).squeeze(),
      y=torch.randint(0, 2, (1,)).squeeze().float(),
    )


class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 1)

  def forward(self, data: Synthetic) -> torch.Tensor:
    return self.fc(data.x.unsqueeze(-1)).squeeze(-1)

  def loss(self, output: torch.Tensor, data: Synthetic) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output.squeeze(), data.y.float())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=4,
    )


def init(model: SimpleModel) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState):
  return AgentState(params=dict(server_state.model_params), metrics={}), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={k: torch.stack([s.params[k] for s in agent_states]).mean(0) for k in agent_states[0].params},
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state.params), round=inter_state.round + 1)


def test():
  from ifed import federate
  server_state = init(SimpleModel())
  agent_state, inter_state = prepare(server_state)
  builder = Synthetic()
  dataset = []
  for _ in range(10):
    rec = builder.make()
    if rec is not None:
      dataset.append(rec)
  result = federate(SimpleModel, agent_state, Synthetic=dataset)
  aggr = aggregate([result, result])
  final = finalize(aggr, inter_state)
  print(f"finalize() => round={final.round}")


if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    ifed("task test $taskDir")
  }
}
