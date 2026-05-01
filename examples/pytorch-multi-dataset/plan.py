"""
Multi-Dataset — Federated PyTorch Plan
======================================
Demonstrates using fields from multiple datasets in a single federated task.
The model concatenates Iris features with the SelfTest count as the input
to the classifier and uses the count again in the loss as a per-sample
weight.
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
# Two separate datasets — the model uses both via typed parameters
# ---------------------------------------------------------------------------

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)


class SelfTest(Dataset):
  count = field(int)


class MultiInputModel(nn.Module):
  def __init__(self):
    super().__init__()
    # 4 Iris features + 1 SelfTest count feature.
    self.fc1 = nn.Linear(5, 8)
    self.fc2 = nn.Linear(8, 3)

  def forward(self, iris: Iris, self_test: SelfTest) -> torch.Tensor:
    x = torch.cat([
      iris.sepal_length.unsqueeze(1),
      iris.sepal_width.unsqueeze(1),
      iris.petal_length.unsqueeze(1),
      iris.petal_width.unsqueeze(1),
      self_test.count.float().unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, iris: Iris, self_test: SelfTest) -> torch.Tensor:
    ce = torch.nn.functional.cross_entropy(output, iris.species.long(), reduction='none')
    weights = self_test.count.float().clamp(min=1.0)
    weights = weights / weights.mean()
    return (ce * weights).mean()

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01),
      local_epochs=1,
      batch_size=4,
    )


def init() -> ServerState:
  return ServerState(model_params=MultiInputModel().state_dict(), round=0)


def prepare(server_state: ServerState):
  return dict(server_state.model_params), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)


def test():
  from ifed import federate

  server_state = init()
  agent_state, inter_state = prepare(server_state)

  def run_agent(name: str) -> AgentState:
    iris_data = [
      Iris.Record(
        sepal_length=torch.tensor(5.1 + i * 0.3),
        sepal_width=torch.tensor(3.5 - i * 0.1),
        petal_length=torch.tensor(1.4 + i * 0.5),
        petal_width=torch.tensor(0.2 + i * 0.2),
        species=torch.tensor(i % 3),
      )
      for i in range(6)
    ]
    self_test_data = [
      SelfTest.Record(count=torch.tensor(i + 1))
      for i in range(6)
    ]
    result = federate(MultiInputModel, agent_state, Iris=iris_data, SelfTest=self_test_data)
    print(f"{name}: federate() => {list(result.keys())}")
    return AgentState(result)

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
