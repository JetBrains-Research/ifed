"""
Multi-Dataset — Federated PyTorch Plan
======================================
Demonstrates using fields from multiple datasets in a single federated task.
The model receives features from one dataset and labels from another via
signature-driven data binding.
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


# ---------------------------------------------------------------------------
# Two separate datasets — the model uses both via typed parameters
# ---------------------------------------------------------------------------

class Features(Dataset):
  x0 = field(float)
  x1 = field(float)


class Labels(Dataset):
  label = field(int)


class MultiInputModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(2, 8)
    self.fc2 = nn.Linear(8, 3)

  def forward(self, features: Features, labels: Labels) -> torch.Tensor:
    x = torch.stack([features.x0, features.x1], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, labels: Labels) -> torch.Tensor:
    return F.cross_entropy(output, labels.label.long())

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
    features = [
      Features.Record(x0=torch.tensor(float(i)), x1=torch.tensor(float(i * 2)))
      for i in range(6)
    ]
    labels = [
      Labels.Record(label=torch.tensor(i % 3))
      for i in range(6)
    ]
    result = federate(MultiInputModel, agent_state, Features=features, Labels=labels)
    print(f"{name}: federate() => {list(result.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
