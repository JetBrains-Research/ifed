"""
AdamW Optimizer — Federated PyTorch Plan
========================================
A deeper Iris classifier using AdamW with weight decay, multiple local epochs,
and a smaller batch size. Demonstrates optimizer tuning and training
hyperparameters.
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


class DeeperClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 32)
    self.fc2 = nn.Linear(32, 16)
    self.fc3 = nn.Linear(16, 3)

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
    x = torch.relu(self.fc2(x))
    return self.fc3(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(
        optimizer=Optimizer.AdamW(lr=0.001, weight_decay=0.01),
        local_epochs=3,
      ),
      batch_size=16,
    )


def init(model: DeeperClassifier) -> ServerState:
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

  model = DeeperClassifier()
  server_state = init(model)
  print(f"init() => round={server_state.round}, params={len(server_state.model_params)} tensors")

  agent_state, inter_state = prepare(server_state)

  def run_agent(name: str) -> AgentState:
    dataset = [
      Iris.Record(
        sepal_length=torch.randn(1).squeeze(),
        sepal_width=torch.randn(1).squeeze(),
        petal_length=torch.randn(1).squeeze(),
        petal_width=torch.randn(1).squeeze(),
        species=torch.randint(0, 3, (1,)).squeeze(),
      )
      for _ in range(20)
    ]
    result = federate(DeeperClassifier, agent_state, Iris=dataset)
    print(f"{name}: federate() => {list(result.params.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
