package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.AfterEach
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
  fun `pytorch new, test, run, view`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    val depsDir = createLocalDeps(tmpDir.resolve("deps"))
    ifed("task pytorch $taskDir")

    // task test runs torch.jit.script + full federate cycle (init -> prepare -> federate -> aggregate -> finalize)
    ifed("task test $taskDir")

    ifed("task run --deps-dir $depsDir $taskDir")
    val runDir = taskDir.resolve("runs").toFile().listFiles()?.first { it.isDirectory }!!
    val stateFile = runDir.listFiles()?.first { it.name.endsWith(".state") }!!
    assertTrue(stateFile.length() > 0)
  }

  @Test
  fun `pytorch print trace works in forward (TorchScript via C++ subprocess)`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    val depsDir = createLocalDeps(tmpDir.resolve("deps"))
    ifed("task pytorch $taskDir")

    // forward() compiles to TorchScript and runs from C++ (training_loop.cpp) inside a
    // sandboxed worker subprocess. Its libtorch prim::Print writes to the worker's stdout,
    // which ProcessWorkerRuntime reads back and re-emits via Java println — that path is
    // observable through this test's System.setOut capture.
    //
    // Two prints below cover both conventions: a plain string (validates the new
    // !startsWith("{") filter forwards arbitrary non-JSON output) and a '#'-prefixed string
    // (validates backward compat with the historic prefix convention).
    //
    // Note: server-side callbacks (init/prepare/aggregate/finalize) run as embedded CPython
    // in-process; their print() calls write to OS FD 1 directly, reaching the user's real
    // terminal in production but bypassing the test harness's Java-level System.setOut. We
    // therefore do NOT assert on init() prints here — KotlinToolCommandTest covers the
    // analogous in-process path via Kotlin's println, which routes through System.out and
    // is captured.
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
      assertTrue(output.contains("Tensors:"), "View should contain Tensors section")
      assertTrue(output.contains("params"), "View should contain parameter counts")
      assertTrue(output.contains("F32"), "View should contain dtype")
      assertTrue(output.contains("min="), "View should contain min stat")
      assertTrue(output.contains("max="), "View should contain max stat")
      assertTrue(output.contains("mean="), "View should contain mean stat")
      assertTrue(output.contains("std="), "View should contain std stat")
    }
  }

  @Test
  fun `pytorch transformer dataset with state - test and run`() {
    // Updated to new ifed.Dataset API: instance make(self, record: Source.Record) with state().
    val taskDir = tmpDir.resolve("pt-transformer")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import NewType, Optional
from ifed import Dataset, field, state, FederateConfig, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


class ServerState:
  model_params: dict[str, torch.Tensor]
  round: int
  def __init__(self, model_params=None, round: int = 0):
    self.model_params = model_params or {}
    self.round = round


class InterState:
  round: int
  def __init__(self, round: int = 0):
    self.round = round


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

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01),
      local_epochs=1,
      batch_size=4,
    )


def init() -> ServerState:
  return ServerState(model_params=dict(SimpleModel().state_dict()), round=0)


def prepare(server_state: ServerState):
  return AgentState(server_state.model_params), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in agent_states]).mean(0) for k in agent_states[0]})


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)


def test():
  from ifed import federate
  server_state = init()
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

    // task test: runs full Python cycle including instance make()
    ifed("task test $taskDir")

    // Verify builder .pt is compiled and included in plan bundle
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
  fun `pytorch Dataset API - compile fails when Dataset class is missing from model`() {
    // Updated from dimension-mismatch test: with the new Dataset API the compiler should
    // fail at TorchScript wrapper generation if the plan has no nn.Module subclass.
    val taskDir = tmpDir.resolve("pt-nomodel")

    ifed("task pytorch $taskDir")

    // Plan that has a Dataset but no nn.Module at all — compile_plan.py should fail
    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
from ifed import Dataset, field, FederateConfig, Optimizer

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
      // compile_plan.py raises ValueError("No nn.Module subclass found in plan.py")
      assertTrue(msg.isNotEmpty(), "Exception must carry an error message")
    }
  }

  @Test
  fun `pytorch Dataset API - compile succeeds for multidim field Dataset model`() {
    // Updated from shape-multidim test: uses ifed.Dataset with field(float, size=4).
    // The wrapper replaces data: MyData with Dict[str, Tensor] so TorchScript compiles.
    val taskDir = tmpDir.resolve("pt-shape-multidim")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import NewType
from ifed import Dataset, field, FederateConfig, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


class ServerState:
  model_params: dict[str, torch.Tensor]
  round: int
  def __init__(self, model_params=None, round: int = 0):
    self.model_params = model_params or {}
    self.round = round


class InterState:
  round: int
  def __init__(self, round: int = 0):
    self.round = round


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

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(optimizer=Optimizer.Sgd(lr=0.01))


def init() -> ServerState:
  return ServerState(model_params=dict(Model().state_dict()), round=0)

def prepare(s: ServerState):
  return AgentState(s.model_params), InterState(round=s.round)

def aggregate(states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in states]).mean(0) for k in states[0]})

def finalize(a: AggrState, i: InterState) -> ServerState:
  return ServerState(model_params=dict(a), round=i.round + 1)

def test():
  pass
      """.trimIndent()
    )

    // Should compile successfully — field(float, size=4) provides a Dict entry "features"
    // of shape [batch, 4] which matches nn.Linear(4, 3)
    val planBundle = tmpDir.resolve("pt-shape-multidim-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    plan.serialize()  // should not throw
  }

  @Test
  fun `pytorch Dataset API - compile succeeds for scalar fields Dataset model`() {
    // Updated from shape-scalars test: uses ifed.Dataset with multiple scalar field(float).
    // The wrapper concatenates them as individual Dict entries.
    val taskDir = tmpDir.resolve("pt-shape-scalars")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import NewType
from ifed import Dataset, field, FederateConfig, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


class ServerState:
  model_params: dict[str, torch.Tensor]
  round: int
  def __init__(self, model_params=None, round: int = 0):
    self.model_params = model_params or {}
    self.round = round


class InterState:
  round: int
  def __init__(self, round: int = 0):
    self.round = round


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

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(optimizer=Optimizer.Sgd(lr=0.01))


def init() -> ServerState:
  return ServerState(model_params=dict(Model().state_dict()), round=0)

def prepare(s: ServerState):
  return AgentState(s.model_params), InterState(round=s.round)

def aggregate(states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in states]).mean(0) for k in states[0]})

def finalize(a: AggrState, i: InterState) -> ServerState:
  return ServerState(model_params=dict(a), round=i.round + 1)

def test():
  pass
      """.trimIndent()
    )

    // Should compile successfully — 4 scalar fields => 4 Dict entries stacked to [batch, 4]
    val planBundle = tmpDir.resolve("pt-shape-scalars-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    plan.serialize()  // should not throw
  }

  @Test
  fun `pytorch generator dataset with state - test`() {
    // Updated to new ifed.Dataset API: instance make(self) with state() descriptors
    // instead of @classmethod make(cls) with cls.counter state.
    val taskDir = tmpDir.resolve("pt-generator")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import NewType, Optional
from ifed import Dataset, field, state, FederateConfig, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


class ServerState:
  model_params: dict[str, torch.Tensor]
  round: int
  def __init__(self, model_params=None, round: int = 0):
    self.model_params = model_params or {}
    self.round = round


class InterState:
  round: int
  def __init__(self, round: int = 0):
    self.round = round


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

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01),
      local_epochs=1,
      batch_size=4,
    )


def init() -> ServerState:
  return ServerState(model_params=dict(SimpleModel().state_dict()), round=0)


def prepare(server_state: ServerState):
  return AgentState(server_state.model_params), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in agent_states]).mean(0) for k in agent_states[0]})


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)


def test():
  from ifed import federate
  server_state = init()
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

    // task test: runs full Python cycle including generator make() instance method
    ifed("task test $taskDir")
  }
}
