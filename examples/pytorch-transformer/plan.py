"""
Dataset Transformer — Federated PyTorch Plan
=============================================
Demonstrates virtual dataset transformers: a builder that transforms raw Iris
records into a derived dataset, with filtering and persistent state.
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
# Base dataset — loaded from the Iris parquet file
# ---------------------------------------------------------------------------

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)


# ---------------------------------------------------------------------------
# Transformed dataset — built from Iris via make()
# ---------------------------------------------------------------------------

class Features(Dataset):
  features = field(float, size=4)
  label = field(int)

  # State fields persist across make() calls but are not data fields
  accepted = state(int)

  def make(self, r: "Iris.Record") -> "Optional[Features.Record]":
    # Filter out records with small sepals
    if r.sepal_length.item() < 4.5:
      return None

    self.accepted += 1
    return Features.Record(
      features=torch.stack([r.sepal_length, r.sepal_width, r.petal_length, r.petal_width]),
      label=r.species,
    )


class FeatureModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def forward(self, data: Features) -> torch.Tensor:
    x = torch.relu(self.fc1(data.features))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Features) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.label.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
        local_epochs=1,
      ),
      batch_size=32,
    )


def init(model: FeatureModel) -> ServerState:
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

  model = FeatureModel()
  server_state = init(model)
  agent_state, inter_state = prepare(server_state)

  def run_agent(name: str) -> AgentState:
    # Simulate raw Iris records — some will be filtered by the transformer
    raw = [
      Iris.Record(
        sepal_length=torch.tensor(4.0 + i * 0.3),
        sepal_width=torch.tensor(3.0),
        petal_length=torch.tensor(1.5),
        petal_width=torch.tensor(0.2),
        species=torch.tensor(i % 3),
      )
      for i in range(10)
    ]
    # Transform: Iris.Record -> Features.Record (with filtering)
    builder = Features()
    transformed = []
    for r in raw:
      t = builder.make(r)
      if t is not None:
        transformed.append(t)
    print(f"{name}: {len(raw)} raw -> {len(transformed)} after transform")
    result = federate(FeatureModel, agent_state, Features=transformed)
    print(f"{name}: federate() => {list(result.params.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
