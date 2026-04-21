"""
Linear Regression — Federated PyTorch Plan
==========================================
Learns the function y = 2*x0 + 3*x1 + 1 using federated linear regression.
Demonstrates regression with Adam optimizer and MSE loss.
"""

import torch
import torch.nn as nn
import torch.nn.functional as F
from typing import NewType, Optional

from ifed import Dataset, field, FederateConfig, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


class ServerState:
  def __init__(self, model_params=None, round=0):
    self.model_params = model_params or {}
    self.round = round


class InterState:
  def __init__(self, round=0):
    self.round = round


class Regression(Dataset):
  x0 = field(float)
  x1 = field(float)
  y = field(float)


class LinearModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.linear = nn.Linear(2, 1)

  def forward(self, data: Regression) -> torch.Tensor:
    x = torch.stack([data.x0, data.x1], dim=1)
    return self.linear(x).squeeze(-1)

  def loss(self, output: torch.Tensor, data: Regression) -> torch.Tensor:
    return F.mse_loss(output, data.y.float())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Adam(lr=0.01),
      local_epochs=2,
      batch_size=8,
    )


def init() -> ServerState:
  return ServerState(model_params=LinearModel().state_dict(), round=0)


def prepare(server_state: ServerState):
  return dict(server_state.model_params), InterState(round=server_state.round)


def aggregate(agent_states):
  return {
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  }


def finalize(aggr_state, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)


def test():
  from ifed import federate

  server_state = init()
  agent_state, inter_state = prepare(server_state)

  def run_agent(name: str):
    dataset = [
      Regression.Record(
        x0=torch.tensor(float(i)),
        x1=torch.tensor(float(i + 1)),
        y=torch.tensor(float(2 * i + 3 * (i + 1) + 1)),
      )
      for i in range(10)
    ]
    result = federate(LinearModel, agent_state, Regression=dataset)
    print(f"{name}: federate() => {list(result.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
