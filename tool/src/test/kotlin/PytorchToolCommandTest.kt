package org.jetbrains.ifed.tool

import kotlinx.cli.ExperimentalCli
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 8, unit = TimeUnit.MINUTES)
@Tag("slow")
class PytorchToolCommandTest {
  @TempDir
  lateinit var tmpDir: Path

  @Test
  fun `pytorch new and play`() {
    val taskDir = tmpDir.resolve("pytorch-task")
    ifed("task pytorch $taskDir")
    ifed("task play $taskDir")
    assertTrue(taskDir.resolve("model.pt").toFile().length() > 0)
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
    load_params(state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(), metrics={"_": 0.0})


def init() -> ServerState:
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
    load_params(state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(), metrics={"_": 0.0})


def init() -> ServerState:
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
