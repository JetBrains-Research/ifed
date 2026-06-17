"""Task B — classification: predict the Iris species from all four features.

Imports the same `Iris` schema and `fedavg` helper from the shared
`iris_shared` workspace package that task-a uses.
"""

import torch
import torch.nn as nn
from pathlib import Path
from typing import Dict, NamedTuple, Optional

from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params
from iris_shared import Iris, fedavg


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class ServerState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class ClassifierModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=0.05), local_epochs=2),
      batch_size=32,
    )
    self.net = nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3))

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self))

  def source(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.stack([
      data['sepal_length'], data['sepal_width'],
      data['petal_length'], data['petal_width'],
    ], dim=1)
    return self.net(x)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['species'].long())


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(params=None, round=0)


def prepare(server_state: ServerState):
  return AgentState(params=server_state.params), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AgentState:
  return AgentState(params=fedavg([s.params for s in agent_states]))


def finalize(aggr_state: AgentState, inter_state: InterState) -> ServerState:
  return ServerState(params=aggr_state.params, round=inter_state.round + 1)
