package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class GenericLossCompilationTest {

  @TempDir
  lateinit var tmpDir: Path

  private val processes = mutableListOf<IFedProcess>()

  @AfterEach
  fun tearDown() {
    processes.reversed().forEach { it.close() }
    processes.clear()
  }

  @Test
  fun `model without loss method fails compilation with helpful message`() {
    val taskDir = tmpDir.resolve("pt-no-loss")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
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
  x = field(float)
  y = field(int)

class NoLossModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 1)

  def forward(self, data: MyData) -> torch.Tensor:
    return self.fc(data.x.unsqueeze(-1)).squeeze(-1)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=4)

def init(model: NoLossModel) -> ServerState:
  return ServerState(model_params=dict(NoLossModel().state_dict()), round=0)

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
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("no-loss-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail for model without loss() method")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertContains(msg, "loss", ignoreCase = true,
        message = "Error should mention 'loss', but got: $msg")
    }
  }

  // ---------------------------------------------------------------------------
  // Test 2: model WITH loss(output, data: Dataset) compiles and config has
  //         forward_params/loss_params, no "loss" key
  // ---------------------------------------------------------------------------

  @Test
  fun `model with Dataset-typed loss compiles and config has forward_params and loss_params`() {
    val taskDir = tmpDir.resolve("pt-dataset-loss")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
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

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)

class ClassifierModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, data: Iris) -> torch.Tensor:
    x = torch.cat([
      data.sepal_length.unsqueeze(1),
      data.sepal_width.unsqueeze(1),
      data.petal_length.unsqueeze(1),
      data.petal_width.unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=4)

def init(model: ClassifierModel) -> ServerState:
  return ServerState(model_params=dict(ClassifierModel().state_dict()), round=0)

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
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("dataset-loss-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)

    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry, "Agent plan ZIP must contain config.json")
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    assertFalse(configJson.contains("\"loss\""),
      "Config JSON must not contain a 'loss' key, but got: $configJson")
    assertTrue(configJson.contains("forward_params"),
      "Config JSON must contain forward_params, but got: $configJson")
    assertTrue(configJson.contains("loss_params"),
      "Config JSON must contain loss_params, but got: $configJson")
    assertTrue(configJson.contains("\"Iris\""),
      "Config JSON must reference 'Iris' dataset, but got: $configJson")
    assertTrue(configJson.contains("fields"),
      "Config JSON must use new fields format, but got: $configJson")
  }

  @Test
  fun `compiled config JSON uses flat fields list not input and target`() {
    val taskDir = tmpDir.resolve("pt-fields-format")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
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

class Iris(Dataset):
  sepal_length = field(float)
  species = field(int)

class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 3)

  def forward(self, data: Iris) -> torch.Tensor:
    return self.fc(data.sepal_length.unsqueeze(1))

  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=4)

def init(model: SimpleModel) -> ServerState:
  return ServerState(model_params=dict(SimpleModel().state_dict()), round=0)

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
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("fields-format-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry)
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    assertTrue(configJson.contains("\"fields\""),
      "Config JSON must use 'fields' list (new format), but got: $configJson")
    assertFalse(configJson.contains("\"input\""),
      "Config JSON must not use legacy 'input' key, but got: $configJson")
    assertFalse(configJson.contains("\"target\""),
      "Config JSON must not use legacy 'target' key, but got: $configJson")
    assertTrue(configJson.contains("sepal_length"),
      "Config JSON must list sepal_length field, but got: $configJson")
    assertTrue(configJson.contains("species"),
      "Config JSON must list species field, but got: $configJson")
  }

  @Test
  fun `model with loss method compiles successfully and config JSON has no loss key`() {
    val taskDir = tmpDir.resolve("pt-with-loss")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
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
  x = field(float)
  y = field(int)

class ClassifierModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 3)

  def forward(self, data: MyData) -> torch.Tensor:
    return self.fc(data.x.unsqueeze(-1))

  def loss(self, output: torch.Tensor, data: MyData) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.y.long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=4)

def init(model: ClassifierModel) -> ServerState:
  return ServerState(model_params=dict(ClassifierModel().state_dict()), round=0)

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
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("with-loss-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)

    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry, "Agent plan ZIP must contain config.json")
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    assertFalse(configJson.contains("\"loss\""),
      "Config JSON must not contain a 'loss' key (old format), but got: $configJson")
  }

  // ---------------------------------------------------------------------------
  // Test 5: Dataset with state() field compiles — state is excluded from fields
  // ---------------------------------------------------------------------------

  @Test
  fun `Dataset with state field compiles and state is not in config fields`() {
    val taskDir = tmpDir.resolve("pt-state-field")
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

class Iris(Dataset):
  sepal_length = field(float)
  species = field(int)

class Normalized(Dataset):
  feature = field(float)
  label = field(int)
  accepted = state(int)

  def make(self, record: Iris.Record) -> "Optional[Normalized.Record]":
    if record.sepal_length < 0:
      return None
    self.accepted += 1
    return Normalized.Record(feature=record.sepal_length * 2.0, label=record.species)

class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 3)

  def forward(self, data: Normalized) -> torch.Tensor:
    return self.fc(data.feature.unsqueeze(1))

  def loss(self, output: torch.Tensor, data: Normalized) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.label.long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=4)

def init(model: SimpleModel) -> ServerState:
  return ServerState(model_params=dict(SimpleModel().state_dict()), round=0)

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
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("state-field-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)

    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry, "Agent plan ZIP must contain config.json")
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    assertFalse(configJson.contains("\"accepted\""),
      "state() field 'accepted' must not appear in config fields, but got: $configJson")
    assertTrue(configJson.contains("\"feature\""),
      "data field 'feature' must appear in config fields, but got: $configJson")
    assertTrue(configJson.contains("\"label\""),
      "data field 'label' must appear in config fields, but got: $configJson")
  }

  @Test
  fun `model config() is used instead of federate_config() in new API`() {
    val taskDir = tmpDir.resolve("pt-config-method")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional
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

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)

class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, data: Iris) -> torch.Tensor:
    x = torch.cat([
      data.sepal_length.unsqueeze(1),
      data.sepal_width.unsqueeze(1),
      data.petal_length.unsqueeze(1),
      data.petal_width.unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9), local_epochs=2),
      batch_size=8,
    )

def init(model: SimpleModel) -> ServerState:
  return ServerState(model_params=dict(SimpleModel().state_dict()), round=0)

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
  pass

if __name__ == "__main__":
  test()
      """.trimIndent()
    )

    val planBundle = tmpDir.resolve("config-method-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)

    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry, "Agent plan ZIP must contain config.json")
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    assertTrue(configJson.contains("\"local_epochs\":2") || configJson.contains("\"local_epochs\": 2"),
      "Config should use local_epochs=2 from config() method, but got: $configJson")
    assertTrue(configJson.contains("\"batch_size\":8") || configJson.contains("\"batch_size\": 8"),
      "Config should use batch_size=8 from config() method, but got: $configJson")
  }
}
