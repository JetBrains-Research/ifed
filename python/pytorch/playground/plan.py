import torch
import torch.nn as nn
from typing import Dict, NamedTuple

from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]


class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)


class IrisClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self))

  def forward(self, data: Iris) -> torch.Tensor:
    x = torch.cat([
      data.sepal_length.unsqueeze(1),
      data.sepal_width.unsqueeze(1),
      data.petal_length.unsqueeze(1),
      data.petal_width.unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, data: Iris) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.species.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
      batch_size=16,
    )


def init(model: IrisClassifier):
  return AgentState(params=dict(model.state_dict()))


def prepare(server_state: AgentState):
  return server_state, server_state


def aggregate(agent_states: list[AgentState]) -> AgentState:
  return AgentState(
    params={
      k: torch.stack([s.params[k] for s in agent_states]).mean(dim=0)
      for k in agent_states[0].params
    },
  )


def finalize(aggr_state: AgentState, inter_state: AgentState) -> AgentState:
  return aggr_state


if __name__ == "__main__":
  from ifed import federate

  state = AgentState(params=dict(IrisClassifier().state_dict()))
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
  result = federate(IrisClassifier, state, Iris=dataset)
  print(f"params: {list(result.params.keys())}")
