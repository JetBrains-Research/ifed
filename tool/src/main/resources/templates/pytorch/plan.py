"""
Federated PyTorch Plan
======================
This file defines model architecture, server-side federated callbacks
(init / prepare / aggregate / finalize), dataset definitions, and federated
configuration.

The model class (a standard nn.Module) is TorchScript-compiled at
build time.
"""

import torch
import torch.nn as nn
from dataclasses import dataclass, field as dc_field
from typing import NewType

from ifed import Dataset, field, FederateConfig, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


@dataclass
class ServerState:
  model_params: dict[str, torch.Tensor] = dc_field(default_factory=dict)
  round: int = 0


@dataclass
class InterState:
  round: int = 0


# ---------------------------------------------------------------------------
# Dataset definition
# ---------------------------------------------------------------------------

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)


# ---------------------------------------------------------------------------
# 1. Model definition — must be a single nn.Module subclass
# ---------------------------------------------------------------------------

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

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
      local_epochs=1,
      batch_size=32,
    )


# ---------------------------------------------------------------------------
# 2. Federated callbacks: init -> prepare -> [federate] -> aggregate -> finalize
# ---------------------------------------------------------------------------

def init() -> ServerState:
  """Return the initial server state."""
  model = SimpleModel()
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Split the server state into (agent_state, inter_state)."""
  return (
    AgentState(server_state.model_params),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """Average agent states into a single aggregated state (FedAvg)."""
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Produce the next iteration's server state from aggregated + inter_state."""
  return ServerState(
    model_params=dict(aggr_state),
    round=inter_state.round + 1,
  )


# ---------------------------------------------------------------------------
# 3. Test function — executed by `ifed test <task>`
# ---------------------------------------------------------------------------

def test():
  """Quick smoke test: init -> prepare -> federate -> aggregate -> finalize."""
  from ifed import federate

  server_state = init()
  print(f"init() => ServerState(round={server_state.round}, params={list(server_state.model_params.keys())})")

  agent_state, inter_state = prepare(server_state)
  print(f"prepare() => (agent: {list(agent_state.keys())}, inter: round={inter_state.round})")

  def run_agent(name: str) -> AgentState:
    n = 5
    dataset = [
      Iris.Record(
        sepal_length=torch.randn(1).squeeze(),
        sepal_width=torch.randn(1).squeeze(),
        petal_length=torch.randn(1).squeeze(),
        petal_width=torch.randn(1).squeeze(),
        species=torch.randint(0, 3, (1,)).squeeze(),
      )
      for _ in range(n)
    ]
    print(f"{name}: dataset = {n} samples")
    result = federate(SimpleModel, agent_state, Iris=dataset)
    print(f"{name}: federate() => {list(result.keys())}")
    return AgentState(result)

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => {list(aggr_state.keys())}")
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => ServerState(round={final_state.round})")


if __name__ == "__main__":
  test()
