"""
AdamW Optimizer — Federated PyTorch Plan
========================================
A deeper Iris classifier using AdamW with weight decay, multiple local epochs,
and a smaller batch size. Demonstrates optimizer tuning and training
hyperparameters.
"""

import torch
import torch.nn as nn
from typing import Dict, List, NamedTuple, Optional
from pathlib import Path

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


class DeeperClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.AdamW(lr=0.001, weight_decay=0.01),
        local_epochs=3,
      ),
      batch_size=16,
    )
    self.fc1 = nn.Linear(4, 32)
    self.fc2 = nn.Linear(32, 16)
    self.fc3 = nn.Linear(16, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars=sc, histograms=hist))

  def source(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.cat([
      data['sepal_length'].unsqueeze(1),
      data['sepal_width'].unsqueeze(1),
      data['petal_length'].unsqueeze(1),
      data['petal_width'].unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    x = torch.relu(self.fc2(x))
    return self.fc3(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['species'].long())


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

  def make_iris(n=20):
    return [
      {
        "sepal_length": torch.randn(1).squeeze(),
        "sepal_width": torch.randn(1).squeeze(),
        "petal_length": torch.randn(1).squeeze(),
        "petal_width": torch.randn(1).squeeze(),
        "species": torch.randint(0, 3, (1,)).squeeze(),
      }
      for _ in range(n)
    ]

  play(__file__, datasets=[
    {"Iris": make_iris()},
    {"Iris": make_iris()},
  ])
