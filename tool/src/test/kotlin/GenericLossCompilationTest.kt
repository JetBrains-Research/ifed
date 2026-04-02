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

  // ---------------------------------------------------------------------------
  // Test 1: model WITHOUT loss method fails compilation
  // ---------------------------------------------------------------------------

  @Test
  fun `model without loss method fails compilation with helpful message`() {
    val taskDir = tmpDir.resolve("pt-no-loss")
    ifed("task pytorch $taskDir")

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
  y: float = field()

class NoLossModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 1)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x.unsqueeze(-1)).squeeze(-1)

  # Note: no loss() method defined — this should cause compilation to fail

def init() -> ServerState:
  return ServerState(model_params=dict(NoLossModel().state_dict()), round=0)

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
  // Test 2: model WITH loss method compiles successfully, config has no "loss" key
  // ---------------------------------------------------------------------------

  @Test
  fun `model with loss method compiles successfully and config JSON has no loss key`() {
    val taskDir = tmpDir.resolve("pt-with-loss")
    ifed("task pytorch $taskDir")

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

class ClassifierModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x.unsqueeze(-1)).squeeze(1)

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, target)

def init() -> ServerState:
  return ServerState(model_params=dict(ClassifierModel().state_dict()), round=0)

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

    val planBundle = tmpDir.resolve("with-loss-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)

    // Should not throw
    val artifacts = plan.serialize()

    // Read the config embedded in the agent plan ZIP
    val zip = ZipFile(artifacts.agentPlan.toFile())
    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry, "Agent plan ZIP must contain config.json")
    val configJson = zip.getInputStream(configEntry).bufferedReader().readText()
    zip.close()

    assertFalse(configJson.contains("\"loss\""),
      "Config JSON must not contain a 'loss' key (old format), but got: $configJson")
  }

  // ---------------------------------------------------------------------------
  // Test 5: loss dimension mismatch caught at compile time
  //   Model outputs shape [batch, 3] (softmax classes) but target is a float scalar —
  //   cross_entropy requires integer targets, not floats. This should fail during
  //   _trial_loss() because the loss computation cannot succeed.
  // ---------------------------------------------------------------------------

  @Test
  fun `loss output and target shape mismatch caught at compile time with helpful error`() {
    val taskDir = tmpDir.resolve("pt-loss-mismatch")
    ifed("task pytorch $taskDir")

    // Model output is [batch, 3] logits; target is a 3-element float vector.
    // cross_entropy expects integer class indices as target, not float vectors —
    // this triggers a shape/type mismatch inside _trial_loss at compile time.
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
  scores: torch.Tensor = field(shape=[3])

class MismatchModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(4, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    # cross_entropy needs scalar int targets, but target here is a [batch, 3] float vector
    return torch.nn.functional.cross_entropy(output, target.long())

def init() -> ServerState:
  return ServerState(model_params=dict(MismatchModel().state_dict()), round=0)

def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(server_state.model_params), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({k: torch.stack([s[k] for s in agent_states]).mean(0) for k in agent_states[0]})

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[MyRecord.features],
    target=MyRecord.scores,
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

    val planBundle = tmpDir.resolve("loss-mismatch-check")
    planBundle.toFile().mkdirs()
    val plan = PytorchTaskPlan(taskDir, planBundle)
    try {
      plan.serialize()
      throw AssertionError("Expected compilation to fail due to loss target shape mismatch")
    } catch (e: Exception) {
      val msg = e.message ?: ""
      // The error from _trial_loss wraps a PyTorch RuntimeError with shape information
      assertTrue(
        msg.contains("loss", ignoreCase = true) || msg.contains("target", ignoreCase = true),
        "Error should mention 'loss' or 'target' shape issue, but got: $msg"
      )
    }
  }
}
