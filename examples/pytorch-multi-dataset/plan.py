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


# ---------------------------------------------------------------------------
# Two separate datasets — the model uses both via typed parameters
# ---------------------------------------------------------------------------

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)


class Counts(Dataset):
  count = field(int)


class MultiInputModel(nn.Module):
  def __init__(self):
    super().__init__()
    # 4 Iris features + 1 count from the Counts dataset.
    self.fc1 = nn.Linear(5, 8)
    self.fc2 = nn.Linear(8, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def forward(self, iris: Iris, counts: Counts) -> torch.Tensor:
    x = torch.cat([
      iris.sepal_length.unsqueeze(1),
      iris.sepal_width.unsqueeze(1),
      iris.petal_length.unsqueeze(1),
      iris.petal_width.unsqueeze(1),
      counts.count.float().unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, iris: Iris, counts: Counts) -> torch.Tensor:
    ce = torch.nn.functional.cross_entropy(output, iris.species.long(), reduction='none')
    weights = counts.count.float().clamp(min=1.0)
    weights = weights / weights.mean()
    return (ce * weights).mean()

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=4,
    )


def init(model: MultiInputModel) -> ServerState:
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

  model = MultiInputModel()
  server_state = init(model)
  agent_state, inter_state = prepare(server_state)

  def run_agent(name: str) -> AgentState:
    iris_data = [
      Iris.Record(
        sepal_length=torch.tensor(5.1 + i * 0.3),
        sepal_width=torch.tensor(3.5 - i * 0.1),
        petal_length=torch.tensor(1.4 + i * 0.5),
        petal_width=torch.tensor(0.2 + i * 0.2),
        species=torch.tensor(i % 3),
      )
      for i in range(6)
    ]
    counts_data = [
      Counts.Record(count=torch.tensor(i + 1))
      for i in range(6)
    ]
    result = federate(MultiInputModel, agent_state, Iris=iris_data, Counts=counts_data)
    print(f"{name}: federate() => {list(result.params.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
