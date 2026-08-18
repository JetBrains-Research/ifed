"""Task A — regression: predict sepal_width from sepal_length.

Uses the `Iris` schema and `fedavg` helper from the shared `iris_shared`
workspace package, so this task carries no dataset definition of its own.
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


class RegressionModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=0.01), local_epochs=2),
      batch_size=32,
    )
    self.linear = nn.Linear(1, 1)

  def load(self, state: AgentState) -> None:
    load_params(state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params())

  def source(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.linear(data['sepal_length'].unsqueeze(1)).squeeze(-1)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output, data['sepal_width'])


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(params=None, round=0)


def prepare(server_state: ServerState):
  return AgentState(params=server_state.params), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AgentState:
  return AgentState(params=fedavg([s.params for s in agent_states]))


def finalize(aggr_state: AgentState, inter_state: InterState) -> ServerState:
  return ServerState(params=aggr_state.params, round=inter_state.round + 1)


if __name__ == "__main__":
  from ifed.player import play

  def make_iris():
    return [
      {
        "sepal_length": torch.tensor(5.0 + i * 0.2),
        "sepal_width": torch.tensor(3.0 + i * 0.1),
        "petal_length": torch.tensor(1.5),
        "petal_width": torch.tensor(0.2),
        "species": torch.tensor(0),
      }
      for i in range(10)
    ]

  play(__file__, datasets=[
    {"Iris": make_iris()},
    {"Iris": make_iris()},
  ])
