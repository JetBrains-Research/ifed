"""
Dataset Generator — Federated PyTorch Plan
==========================================
Demonstrates generator virtual datasets: agents produce synthetic training
data on-the-fly without needing any physical dataset.
"""

import torch
import torch.nn as nn
from typing import Dict, NamedTuple, Optional

from ifed import Dataset, field, state, FederateConfig, Flow, Optimizer, load_params, dump_params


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


# ---------------------------------------------------------------------------
# Generator dataset — no base dataset, produces synthetic records
# ---------------------------------------------------------------------------

class Synthetic(Dataset):
  x = field(float, size=4)
  label = field(int)

  # State fields control generation
  counter = state(int)
  limit = state(int)

  def make(self) -> "Optional[Synthetic.Record]":
    if self.counter >= 50:
      return None  # stop generating

    self.counter += 1
    # Generate random features and a binary label based on feature sum
    x = torch.randn(4)
    label = torch.tensor(1 if x.sum().item() > 0 else 0)
    return Synthetic.Record(x=x, label=label)


class BinaryClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 2)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def forward(self, data: Synthetic) -> torch.Tensor:
    x = torch.relu(self.fc1(data.x))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Synthetic) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.label.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=16,
    )


def init(model: BinaryClassifier) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


def test():
  from ifed_player import play

  play(__file__, agents=2)


if __name__ == "__main__":
  test()
