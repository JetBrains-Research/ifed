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
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
class RLCompilationTest {

  @TempDir
  lateinit var tmpDir: Path

  private val processes = mutableListOf<IFedProcess>()

  @AfterEach
  fun tearDown() {
    processes.reversed().forEach { it.close() }
    processes.clear()
  }

  @Test
  fun `PPO-style plan with preprocess compiles and config has context fields`() {
    val taskDir = tmpDir.resolve("pt-ppo-ok")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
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

@dataclass
class PPOContext:
  advantage: torch.Tensor
  old_value: torch.Tensor

class Experience(Dataset):
  state = field(float, size=4)
  action = field(int)
  reward = field(float)
  old_log_prob = field(float)

class PPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(4, 2)
    self.value_head = nn.Linear(4, 1)

  def forward(self, data: Experience) -> torch.Tensor:
    return self.fc(data.state)

  def preprocess(self, data: Experience) -> PPOContext:
    adv = data.reward - self.value_head(data.state).squeeze(-1)
    old_val = self.value_head(data.state).squeeze(-1)
    return PPOContext(advantage=adv, old_value=old_val)

  def loss(self, output: torch.Tensor, ctx: PPOContext, data: Experience) -> torch.Tensor:
    log_probs = F.log_softmax(output, dim=-1)
    chosen = log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    ratio = torch.exp(chosen - data.old_log_prob)
    unclipped = ratio * ctx.advantage
    clipped = torch.clamp(ratio, 0.8, 1.2) * ctx.advantage
    return -torch.min(unclipped, clipped).mean()

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-4), local_epochs=2),
      batch_size=4,
      preprocess_cache=True,
    )

def init(model: PPOModel) -> ServerState:
  return ServerState(model_params=dict(PPOModel().state_dict()), round=0)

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

    val planBundle = tmpDir.resolve("ppo-ok-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry, "Agent plan ZIP must contain config.json")
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    val config = org.jetbrains.ifed.engine.pytorch.common.FederateConfigJson.parse(configJson)

    assertTrue(config.hasContext,
      "has_context must be true for PPO-style plan, but got: $configJson")
    assertEquals(listOf("Experience"), config.preprocessParams,
      "preprocess_params must be ['Experience'], but got: ${config.preprocessParams}")
    assertTrue(config.preprocessCache,
      "preprocess_cache must be true (opt-in), but got: ${config.preprocessCache}")
    assertTrue(config.forwardParams.contains("Experience"),
      "forward_params must include Experience, but got: ${config.forwardParams}")
    assertTrue(config.lossParams.contains("Experience"),
      "loss_params must include Experience, but got: ${config.lossParams}")
  }

  // ---------------------------------------------------------------------------
  // Test 2: 3-arg loss without preprocess fails with a clear error
  // ---------------------------------------------------------------------------

  @Test
  fun `3-arg loss without preprocess fails compilation`() {
    val taskDir = tmpDir.resolve("pt-no-preprocess")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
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

@dataclass
class SomeCtx:
  val: torch.Tensor

class Experience(Dataset):
  x = field(float)
  y = field(int)

class BadModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 2)

  def forward(self, data: Experience) -> torch.Tensor:
    return self.fc(data.x.unsqueeze(-1))

  def loss(self, output: torch.Tensor, ctx: SomeCtx, data: Experience) -> torch.Tensor:
    return output.sum() * ctx.val.sum()

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=4)

def init(model: BadModel) -> ServerState:
  return ServerState(model_params=dict(BadModel().state_dict()), round=0)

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

    val planBundle = tmpDir.resolve("no-preprocess-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail for 3-arg loss without preprocess")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertContains(msg, "preprocess", ignoreCase = true,
        message = "Error should mention 'preprocess', but got: $msg")
      assertContains(msg, "Dataset", ignoreCase = true,
        message = "Error should mention 'Dataset subclass' contract, but got: $msg")
    }
  }

  @Test
  fun `preprocess returning a different context class than loss uses fails compilation`() {
    val taskDir = tmpDir.resolve("pt-ctx-mismatch")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
from dataclasses import dataclass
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

@dataclass
class PPOContext:
  advantage: torch.Tensor

@dataclass
class OtherContext:
  other: torch.Tensor

class Experience(Dataset):
  x = field(float)
  y = field(int)

class MismatchModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 2)

  def forward(self, data: Experience) -> torch.Tensor:
    return self.fc(data.x.unsqueeze(-1))

  def preprocess(self, data: Experience) -> PPOContext:
    return PPOContext(advantage=data.x)

  def loss(self, output: torch.Tensor, ctx: OtherContext, data: Experience) -> torch.Tensor:
    return output.sum() * ctx.other.sum()

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=4)

def init(model: MismatchModel) -> ServerState:
  return ServerState(model_params=dict(MismatchModel().state_dict()), round=0)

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

    val planBundle = tmpDir.resolve("ctx-mismatch-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail for preprocess/loss context mismatch")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      assertContains(msg, "mismatch", ignoreCase = true,
        message = "Error should mention 'mismatch', but got: $msg")
      assertContains(msg, "PPOContext", ignoreCase = true,
        message = "Error should mention the preprocess return type 'PPOContext', but got: $msg")
      assertContains(msg, "OtherContext", ignoreCase = true,
        message = "Error should mention the loss context type 'OtherContext', but got: $msg")
    }
  }

  @Test
  fun `frozen submodule prefix is detected in compiled config`() {
    val taskDir = tmpDir.resolve("pt-frozen-sub")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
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

@dataclass
class PolicyCtx:
  logp_ref: torch.Tensor

class Experience(Dataset):
  state = field(float, size=4)
  action = field(int)

class PPOWithRef(nn.Module):
  def __init__(self):
    super().__init__()
    self.policy = nn.Linear(4, 2)
    self.ref_model = nn.Linear(4, 2)
    self.ref_model.requires_grad_(False)

  def forward(self, data: Experience) -> torch.Tensor:
    return self.policy(data.state)

  def preprocess(self, data: Experience) -> PolicyCtx:
    ref_out = self.ref_model(data.state)
    logp_ref = F.log_softmax(ref_out, dim=-1).gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    return PolicyCtx(logp_ref=logp_ref)

  def loss(self, output: torch.Tensor, ctx: PolicyCtx, data: Experience) -> torch.Tensor:
    logp = F.log_softmax(output, dim=-1).gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    return (logp - ctx.logp_ref).pow(2).mean()

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1), batch_size=4)

def init(model: PPOWithRef) -> ServerState:
  return ServerState(model_params=dict(PPOWithRef().state_dict()), round=0)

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

    val planBundle = tmpDir.resolve("frozen-sub-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry)
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    val config = org.jetbrains.ifed.engine.pytorch.common.FederateConfigJson.parse(configJson)
    // Frozen-ref filtering moved to compile-time AST rewriter; only has_context
    // remains in the JSON contract.
    assertTrue(config.hasContext,
      "RL plan with preprocess must have has_context=true; got: ${config.hasContext}")
  }

  @Test
  fun `scripted PPO model exposes preprocess method and produces config and model artifacts`() {
    val taskDir = tmpDir.resolve("pt-ppo-artifacts")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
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

@dataclass
class PPOContext:
  advantage: torch.Tensor

class Experience(Dataset):
  state = field(float, size=4)
  action = field(int)
  reward = field(float)

class PPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(4, 2)
    self.value_head = nn.Linear(4, 1)

  def forward(self, data: Experience) -> torch.Tensor:
    return self.fc(data.state)

  def preprocess(self, data: Experience) -> PPOContext:
    adv = data.reward - self.value_head(data.state).squeeze(-1)
    return PPOContext(advantage=adv)

  def loss(self, output: torch.Tensor, ctx: PPOContext, data: Experience) -> torch.Tensor:
    log_probs = F.log_softmax(output, dim=-1)
    chosen = log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    return (-chosen * ctx.advantage).mean()

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-4), local_epochs=1), batch_size=4)

def init(model: PPOModel) -> ServerState:
  return ServerState(model_params=dict(PPOModel().state_dict()), round=0)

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

    val planBundle = tmpDir.resolve("ppo-artifacts-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val entries = zip.entries().toList().map { it.name }.toSet()

    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry, "Agent plan ZIP must contain config.json")
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()

    val modelEntry = entries.firstOrNull { it.endsWith("model.pt") || it == "model.pt" }
    assertNotNull(modelEntry, "Agent plan ZIP must contain a model.pt entry; entries: $entries")
    val modelBytesLen = zip.getInputStream(zip.getEntry(modelEntry)).readBytes().size
    zip.close()

    assertTrue(modelBytesLen > 0,
      "Compiled model.pt must be non-empty, got $modelBytesLen bytes")

    val config = org.jetbrains.ifed.engine.pytorch.common.FederateConfigJson.parse(configJson)
    assertTrue(config.hasContext,
      "has_context must be true when preprocess is present, but got: ${config.hasContext}")
    assertEquals(listOf("Experience"), config.preprocessParams,
      "preprocess_params must be ['Experience'], but got: ${config.preprocessParams}")
    assertFalse(config.preprocessCache,
      "preprocess_cache defaults to false when not opted in, but got: ${config.preprocessCache}")
  }

  @Test
  fun `supervised plan without preprocess still compiles with has_context false`() {
    val taskDir = tmpDir.resolve("pt-supervised-regress")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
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
  species = field(int)

class ClassifierModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(2, 3)

  def forward(self, data: Iris) -> torch.Tensor:
    x = torch.stack([data.sepal_length, data.sepal_width], dim=-1)
    return self.fc(x)

  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return F.cross_entropy(output, data.species.long())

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

    val planBundle = tmpDir.resolve("supervised-regress-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    val artifacts = plan.serialize()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry)
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    val config = org.jetbrains.ifed.engine.pytorch.common.FederateConfigJson.parse(configJson)

    assertFalse(config.hasContext,
      "has_context must be false for supervised plan without preprocess, got: ${config.hasContext}")
    assertTrue(config.preprocessParams.isEmpty(),
      "preprocess_params must be empty for supervised plan, got: ${config.preprocessParams}")
    assertFalse(config.preprocessCache,
      "preprocess_cache must be false by default, got: ${config.preprocessCache}")
    assertTrue(config.forwardParams.contains("Iris"),
      "forward_params must include Iris, got: ${config.forwardParams}")
    assertTrue(config.lossParams.contains("Iris"),
      "loss_params must include Iris, got: ${config.lossParams}")
  }
}
