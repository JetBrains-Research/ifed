"""
Dataset Generator — Federated PyTorch Plan
==========================================
Demonstrates generator data: agents produce synthetic training
data on-the-fly in source() without needing any physical dataset.
"""

import torch
import torch.nn as nn
from pathlib import Path
from typing import Dict, NamedTuple, Optional

from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class BinaryClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=16,
    )
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 2)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def source(self) -> Dict[str, torch.Tensor]:
    n = 128
    x = torch.randn(n, 4)
    label = (x.sum(dim=1) > 0).long()
    return {"x": x, "label": label}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.relu(self.fc1(data['x']))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['label'].long())


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)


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
