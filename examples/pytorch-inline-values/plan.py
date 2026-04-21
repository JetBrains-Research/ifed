"""
Data: Inline Values — Federated PyTorch Plan
============================================
Minimal classifier with dataset records defined directly in simulation.yaml.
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


class Train(Dataset):
  x0 = field(float)
  x1 = field(float)
  label = field(int)


class SimpleClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(2, 3)

  def forward(self, data: Train) -> torch.Tensor:
    x = torch.stack([data.x0, data.x1], dim=1)
    return self.fc(x)

  def loss(self, output: torch.Tensor, data: Train) -> torch.Tensor:
    return F.cross_entropy(output, data.label.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01),
      local_epochs=1,
      batch_size=4,
    )


def init() -> ServerState:
  return ServerState(model_params=SimpleClassifier().state_dict(), round=0)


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

  dataset = [
    Train.Record(x0=torch.tensor(1.0), x1=torch.tensor(2.0), label=torch.tensor(0)),
    Train.Record(x0=torch.tensor(3.0), x1=torch.tensor(1.0), label=torch.tensor(1)),
    Train.Record(x0=torch.tensor(2.0), x1=torch.tensor(3.0), label=torch.tensor(2)),
  ]
  result = federate(SimpleClassifier, agent_state, Train=dataset)
  print(f"federate() => {list(result.keys())}")


if __name__ == "__main__":
  test()
