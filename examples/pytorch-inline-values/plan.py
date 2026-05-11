"""
Data: Inline Values — Federated PyTorch Plan
============================================
Iris classifier with dataset records defined directly in simulation.yaml.
"""

import torch
import torch.nn as nn
from typing import Dict, NamedTuple

from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params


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


class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)


class IrisClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def forward(self, data: Iris) -> torch.Tensor:
    x = torch.cat([
      data.sepal_length.unsqueeze(1),
      data.sepal_width.unsqueeze(1),
      data.petal_length.unsqueeze(1),
      data.petal_width.unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=4,
    )


def init(model: IrisClassifier) -> ServerState:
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
  from ifed import federate

  model = IrisClassifier()
  server_state = init(model)
  agent_state, inter_state = prepare(server_state)

  dataset = [
    Iris.Record(
      sepal_length=torch.tensor(5.1), sepal_width=torch.tensor(3.5),
      petal_length=torch.tensor(1.4), petal_width=torch.tensor(0.2),
      species=torch.tensor(0),
    ),
    Iris.Record(
      sepal_length=torch.tensor(7.0), sepal_width=torch.tensor(3.2),
      petal_length=torch.tensor(4.7), petal_width=torch.tensor(1.4),
      species=torch.tensor(1),
    ),
    Iris.Record(
      sepal_length=torch.tensor(6.3), sepal_width=torch.tensor(3.3),
      petal_length=torch.tensor(6.0), petal_width=torch.tensor(2.5),
      species=torch.tensor(2),
    ),
  ]
  result = federate(IrisClassifier, agent_state, Iris=dataset)
  print(f"federate() => {list(result.params.keys())}")


if __name__ == "__main__":
  test()
