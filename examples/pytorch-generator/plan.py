"""
Dataset Generator — Federated PyTorch Plan
==========================================
Demonstrates generator virtual datasets: agents produce synthetic training
data on-the-fly without needing any physical dataset.
"""

import torch
import torch.nn as nn
from typing import NewType, Optional

from ifed import Dataset, field, state, FederateConfig, Optimizer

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
# Generator dataset — no base dataset, produces synthetic records
# ---------------------------------------------------------------------------

class Synthetic(Dataset):
  x = field(float, size=4)
  label = field(int)

  # State fields control generation
  counter = state(int)
  limit = state(int)

  @classmethod
  def make(cls) -> "Optional[Synthetic.Record]":
    if cls.counter >= 50:
      return None  # stop generating

    cls.counter += 1
    # Generate random features and a binary label based on feature sum
    x = torch.randn(4)
    label = torch.tensor(1 if x.sum().item() > 0 else 0)
    return cls.Record(x=x, label=label)


class BinaryClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 2)

  def forward(self, data: Synthetic) -> torch.Tensor:
    x = torch.relu(self.fc1(data.x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, data: Synthetic) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.label.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01),
      local_epochs=1,
      batch_size=16,
    )


def init() -> ServerState:
  return ServerState(model_params=BinaryClassifier().state_dict(), round=0)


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
    # Simulate the generator: produce records until make() returns None
    Synthetic.counter = 0
    dataset = []
    while True:
      r = Synthetic.make()
      if r is None:
        break
      dataset.append(r)
    print(f"{name}: generated {len(dataset)} synthetic records")
    result = federate(BinaryClassifier, agent_state, Synthetic=dataset)
    print(f"{name}: federate() => {list(result.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
