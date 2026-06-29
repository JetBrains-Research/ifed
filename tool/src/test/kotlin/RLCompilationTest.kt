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
import java.util.zip.ZipFile
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCli::class)
@Timeout(value = 3, unit = TimeUnit.MINUTES)
@Tag("pytorch")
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
  fun `scripted PPO model exposes preprocess method and produces config and model artifacts`() = runTest {
    val taskDir = tmpDir.resolve("pt-ppo-artifacts")
    ifed("task pytorch $taskDir")

    taskDir.resolve("plan.py").toFile().writeText(
      """
import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass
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

@dataclass
class PPOContext:
  advantage: torch.Tensor

class Experience(Dataset):
  state = Float(4)
  action = Integer()
  reward = Float()

class PPOModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-4), local_epochs=1),
      batch_size=4,
    )
    self.fc = nn.Linear(4, 2)
    self.value_head = nn.Linear(4, 1)

  def source(self, exp: Experience) -> Dict[str, torch.Tensor]:
    return exp.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc(data['state'])

  def preprocess(self, data: Dict[str, torch.Tensor]) -> PPOContext:
    adv = data['reward'] - self.value_head(data['state']).squeeze(-1)
    return PPOContext(advantage=adv)

  def loss(self, output: torch.Tensor, ctx: PPOContext, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    log_probs = F.log_softmax(output, dim=-1)
    chosen = log_probs.gather(1, data['action'].long().unsqueeze(1)).squeeze(1)
    return (-chosen * ctx.advantage).mean()

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

def init(dir) -> ServerState:
  return ServerState(model_params=None, round=0)

def prepare(server_state: ServerState):
  return AgentState(params=server_state.model_params, metrics={}), InterState(round=server_state.round)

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
    val artifacts = plan.compile()

    val zip = ZipFile(artifacts.agentPlan.toFile())
    val entries = zip.entries().toList().map { it.name }.toSet()

    val configEntry = zip.getEntry("config.json")
    assertNotNull(configEntry, "Agent plan ZIP must contain config.json")

    val modelEntry = entries.firstOrNull { it.endsWith("model.pt") || it == "model.pt" }
    assertNotNull(modelEntry, "Agent plan ZIP must contain a model.pt entry; entries: $entries")
    val modelBytesLen = zip.getInputStream(zip.getEntry(modelEntry)).readBytes().size
    zip.close()

    assertTrue(modelBytesLen > 0,
      "Compiled model.pt must be non-empty, got $modelBytesLen bytes")
  }

}
