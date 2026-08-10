"""
Dataset Transformer — Federated PyTorch Plan
=============================================
Demonstrates whole-tensor transforms in source(): filtering raw Iris records
and deriving a stacked feature tensor consumed by forward()/loss().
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


# ---------------------------------------------------------------------------
# Base dataset — loaded from the Iris parquet file
# ---------------------------------------------------------------------------

class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class FeatureModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
        local_epochs=1,
      ),
      batch_size=32,
    )
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars=sc, histograms=hist))

  def source(self, data: Iris) -> Dict[str, torch.Tensor]:
    sepal_length = data.sepal_length.tensor()
    keep = sepal_length >= 4.5
    features = torch.stack([
      sepal_length,
      data.sepal_width.tensor(),
      data.petal_length.tensor(),
      data.petal_width.tensor(),
    ], dim=1)
    return {
      "features": features[keep],
      "label": data.species.tensor()[keep],
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.relu(self.fc1(data['features']))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['label'].long())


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
        "sepal_length": torch.tensor(4.0 + i * 0.3),
        "sepal_width": torch.tensor(3.0),
        "petal_length": torch.tensor(1.5),
        "petal_width": torch.tensor(0.2),
        "species": torch.tensor(i % 3),
      }
      for i in range(10)
    ]

  play(__file__, datasets=[
    {"Iris": make_iris()},
    {"Iris": make_iris()},
  ])
