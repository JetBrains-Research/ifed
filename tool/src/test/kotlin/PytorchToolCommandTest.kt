package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertContains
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

    ifed("task run --server http://localhost:$port $taskDir", join = false, capture = capture).also {
      it.awaitOutput("Task completed", timeoutMs = 120_000)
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
    val taskDir = tmpDir.resolve("pt-transformer")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import NewType, Optional
from ifed import field, FederateConfig, Optimizer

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
class RawRecord:
  x0: torch.Tensor = field()
  x1: torch.Tensor = field()
  y: float = field()

@dataclass
class TransformedRecord:
  features: torch.Tensor = field()
  target: float = field()

  accepted: int = 0  # state: counts accepted records

  @classmethod
  def make(cls, record: RawRecord) -> "Optional[TransformedRecord]":
    cls.accepted += 1
    return cls(features=record.x0 + record.x1, target=record.y)

class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 1)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x.unsqueeze(-1)).squeeze(-1)

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output.squeeze(), target.float())

def init() -> ServerState:
  return ServerState(model_params=dict(SimpleModel().state_dict()), round=0)

def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(server_state.model_params), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in agent_states]).mean(0) for k in agent_states[0]})

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[TransformedRecord.features],
    target=TransformedRecord.target,
    optimizer=Optimizer.Sgd(lr=0.01),
    local_epochs=1,
    batch_size=4,
  )

def test():
  from ifed import federate
  server_state = init()
  agent_state, inter_state = prepare(server_state)
  config = federate_config()
  dataset = [TransformedRecord(features=torch.tensor(1.0), target=2.0) for _ in range(4)]
  result = federate(SimpleModel, agent_state, config, Transformed=dataset)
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

    // task test: runs full Python cycle including make()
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
  fun `pytorch dimension mismatch - compile fails with clear error`() {
    val taskDir = tmpDir.resolve("pt-mismatch")

    ifed("task pytorch $taskDir")

    // Model expects 4 inputs but config only provides 1 field
    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import NewType
from ifed import field, FederateConfig, Optimizer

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
class MyRecord:
  x: torch.Tensor = field()
  y: int = field()

class BigModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, target)

def init() -> ServerState:
  return ServerState(model_params=dict(BigModel().state_dict()), round=0)

def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(server_state.model_params), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in agent_states]).mean(0) for k in agent_states[0]})

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[MyRecord.x],
    target=MyRecord.y,
    optimizer=Optimizer.Sgd(lr=0.01),
    local_epochs=1,
    batch_size=4,
  )

def test():
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("pt-mismatch-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail due to dimension mismatch")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertContains(msg, "dimension mismatch", ignoreCase = true)
      assertContains(msg, "1 input field")
    }
  }

  @Test
  fun `pytorch shape mismatch - field shape does not match model`() {
    val taskDir = tmpDir.resolve("pt-shape-mismatch")

    ifed("task pytorch $taskDir")

    // Model expects 4 inputs but field(shape=[2]) gives width 2
    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import NewType
from ifed import field, FederateConfig, Optimizer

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
class MyRecord:
  features: torch.Tensor = field(shape=[2])
  label: int = field()

class BigModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, target)

def init() -> ServerState:
  return ServerState(model_params=dict(BigModel().state_dict()), round=0)

def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(server_state.model_params), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in agent_states]).mean(0) for k in agent_states[0]})

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[MyRecord.features],
    target=MyRecord.label,
    optimizer=Optimizer.Sgd(lr=0.01),
    local_epochs=1,
    batch_size=4,
  )

def test():
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("pt-shape-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail due to shape mismatch")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertContains(msg, "dimension mismatch", ignoreCase = true)
      assertContains(msg, "width=2")
    }
  }

  @Test
  fun `pytorch shape - one multidim field matches model`() {
    val taskDir = tmpDir.resolve("pt-shape-multidim")

    ifed("task pytorch $taskDir")

    // Model expects 4 inputs, one field(shape=[4]) provides width 4
    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import NewType
from ifed import field, FederateConfig, Optimizer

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
class MyRecord:
  features: torch.Tensor = field(shape=[4])
  label: int = field()

class Model(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(4, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, target)

def init() -> ServerState:
  return ServerState(model_params=dict(Model().state_dict()), round=0)

def prepare(s: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(s.model_params), InterState(round=s.round)

def aggregate(states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in states]).mean(0) for k in states[0]})

def finalize(a: AggrState, i: InterState) -> ServerState:
  return ServerState(model_params=dict(a), round=i.round + 1)

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[MyRecord.features],
    target=MyRecord.label,
    optimizer=Optimizer.Sgd(lr=0.01),
  )

def test():
  pass
      """.trimIndent()
    )

    // Should compile successfully — width 4 matches nn.Linear(4, 3)
    val planBundle = tmpDir.resolve("pt-shape-multidim-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    plan.serialize()  // should not throw
  }

  @Test
  fun `pytorch shape - many scalar fields match model`() {
    val taskDir = tmpDir.resolve("pt-shape-scalars")

    ifed("task pytorch $taskDir")

    // Model expects 4 inputs, four scalar fields provide width 4
    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import NewType
from ifed import field, FederateConfig, Optimizer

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
class MyRecord:
  x0: torch.Tensor = field()
  x1: torch.Tensor = field()
  x2: torch.Tensor = field()
  x3: torch.Tensor = field()
  label: int = field()

class Model(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(4, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, target)

def init() -> ServerState:
  return ServerState(model_params=dict(Model().state_dict()), round=0)

def prepare(s: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(s.model_params), InterState(round=s.round)

def aggregate(states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in states]).mean(0) for k in states[0]})

def finalize(a: AggrState, i: InterState) -> ServerState:
  return ServerState(model_params=dict(a), round=i.round + 1)

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[MyRecord.x0, MyRecord.x1, MyRecord.x2, MyRecord.x3],
    target=MyRecord.label,
    optimizer=Optimizer.Sgd(lr=0.01),
  )

def test():
  pass
      """.trimIndent()
    )

    // Should compile successfully — 4 scalars = width 4 matches nn.Linear(4, 3)
    val planBundle = tmpDir.resolve("pt-shape-scalars-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    plan.serialize()  // should not throw
  }

  @Test
  fun `pytorch generator dataset with state - test`() {
    val taskDir = tmpDir.resolve("pt-generator")

    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import NewType, Optional
from ifed import field, FederateConfig, Optimizer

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
class SyntheticRecord:
  x: torch.Tensor = field()
  y: float = field()

  counter: int = 0    # state: counts generated records
  limit: int = 10     # state: stop after this many

  @classmethod
  def make(cls) -> "Optional[SyntheticRecord]":
    if cls.counter >= cls.limit:
      return None
    cls.counter += 1
    return cls(x=torch.randn(1).squeeze(), y=float(torch.randint(0, 2, (1,)).item()))

class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 1)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x.unsqueeze(-1)).squeeze(-1)

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output.squeeze(), target.float())

def init() -> ServerState:
  return ServerState(model_params=dict(SimpleModel().state_dict()), round=0)

def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(server_state.model_params), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in agent_states]).mean(0) for k in agent_states[0]})

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[SyntheticRecord.x],
    target=SyntheticRecord.y,
    optimizer=Optimizer.Sgd(lr=0.01),
    local_epochs=1,
    batch_size=4,
  )

def test():
  from ifed import federate
  server_state = init()
  agent_state, inter_state = prepare(server_state)
  config = federate_config()
  dataset = [SyntheticRecord.make() for _ in range(4)]
  dataset = [r for r in dataset if r is not None]
  result = federate(SimpleModel, agent_state, config, Synthetic=dataset)
  aggr = aggregate([result, result])
  final = finalize(aggr, inter_state)
  print(f"finalize() => round={final.round}")

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    // task test: runs full Python cycle including generator make()
    ifed("task test $taskDir")
  }
}
