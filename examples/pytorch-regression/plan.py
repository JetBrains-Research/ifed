"""
Linear Regression — Federated PyTorch Plan
==========================================
Learns to predict sepal_width from sepal_length using Iris data.
Demonstrates regression with Adam optimizer and MSE loss.
"""

import torch
import torch.nn as nn
from pathlib import Path
from typing import Dict, List, NamedTuple, Optional

from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, MetricsBundle, load_params, dump_params


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class LinearModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=0.01), local_epochs=2),
      batch_size=32,
    )
    self.linear = nn.Linear(1, 1)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars=sc, histograms=hist))

  def source(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.linear(data['sepal_length'].unsqueeze(1)).squeeze(-1)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output, data['sepal_width'])


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics=MetricsBundle(scalars={}, histograms={}),
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


if __name__ == "__main__":
  from ifed_player import play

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
