"""
Linear Regression — Federated PyTorch Plan
==========================================
Learns to predict sepal_width from sepal_length using Iris data.
Demonstrates regression with Adam optimizer and MSE loss.
"""

import torch
import torch.nn as nn
import torch.nn.functional as F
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


class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)


class LinearModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.linear = nn.Linear(1, 1)

  def forward(self, data: Iris) -> torch.Tensor:
    return self.linear(data.sepal_length.unsqueeze(1)).squeeze(-1)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return F.mse_loss(output, data.sepal_width)

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Adam(lr=0.01),
      local_epochs=2,
      batch_size=32,
    )


def init() -> ServerState:
  return ServerState(model_params=LinearModel().state_dict(), round=0)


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
    dataset = [
      Iris.Record(
        sepal_length=torch.tensor(5.0 + i * 0.2),
        sepal_width=torch.tensor(3.0 + i * 0.1),
        petal_length=torch.tensor(1.5),
        petal_width=torch.tensor(0.2),
        species=torch.tensor(0),
      )
      for i in range(10)
    ]
    result = federate(LinearModel, agent_state, Iris=dataset)
    print(f"{name}: federate() => {list(result.keys())}")
    return AgentState(result)

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
