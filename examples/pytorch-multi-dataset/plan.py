"""
Multi-Dataset — Federated PyTorch Plan
======================================
Demonstrates using fields from multiple datasets in a single federated task.
The model concatenates Iris features with the `count` field from `Counts`
as the input to the classifier and uses the count again in the loss as a
per-sample weight.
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
# Two separate datasets — the model uses both via typed parameters
# ---------------------------------------------------------------------------

class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class Counts(Dataset):
  count = Integer()


class MultiInputModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=4,
    )
    # 4 Iris features + 1 count from the Counts dataset.
    self.fc1 = nn.Linear(5, 8)
    self.fc2 = nn.Linear(8, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars={"_": 0.0}, histograms=hist))

  def source(self, iris: Iris, counts: Counts) -> Dict[str, torch.Tensor]:
    d = iris.tensors()
    d.update(counts.tensors())
    return d

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.cat([
      data['sepal_length'].unsqueeze(1),
      data['sepal_width'].unsqueeze(1),
      data['petal_length'].unsqueeze(1),
      data['petal_width'].unsqueeze(1),
      data['count'].float().unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    ce = torch.nn.functional.cross_entropy(output, data['species'].long(), reduction='none')
    weights = data['count'].float().clamp(min=1.0)
    weights = weights / weights.mean()
    return (ce * weights).mean()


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

  def make_data():
    iris_data = [
      {
        "sepal_length": torch.tensor(5.1 + i * 0.3),
        "sepal_width": torch.tensor(3.5 - i * 0.1),
        "petal_length": torch.tensor(1.4 + i * 0.5),
        "petal_width": torch.tensor(0.2 + i * 0.2),
        "species": torch.tensor(i % 3),
      }
      for i in range(6)
    ]
    counts_data = [
      {"count": torch.tensor(i + 1)}
      for i in range(6)
    ]
    return iris_data, counts_data

  iris1, counts1 = make_data()
  iris2, counts2 = make_data()

  play(__file__, datasets=[
    {"Iris": iris1, "Counts": counts1},
    {"Iris": iris2, "Counts": counts2},
  ])
