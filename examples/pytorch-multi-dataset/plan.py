import torch
import torch.nn as nn
from typing import Dict, NamedTuple

from ifed import Dataset, Float, Int, FederateConfig, Flow, Optimizer, load_params, dump_params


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
  sepal_length = Float
  sepal_width = Float
  petal_length = Float
  petal_width = Float
  species = Int


class Counts(Dataset):
  count = Int


class ModelInput(Dataset):
  features = Float[5]
  species = Int
  weight = Float


def merge(iris: Iris, counts: Counts) -> ModelInput:
  features = torch.stack([
    iris.sepal_length,
    iris.sepal_width,
    iris.petal_length,
    iris.petal_width,
    counts.count.float(),
  ], dim=1)
  return ModelInput(
    features=features,
    species=iris.species,
    weight=counts.count.float().clamp(min=1.0),
  )


class MultiInputModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(5, 8)
    self.fc2 = nn.Linear(8, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def forward(self, data: ModelInput) -> torch.Tensor:
    x = torch.relu(self.fc1(data.features))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: ModelInput) -> torch.Tensor:
    ce = torch.nn.functional.cross_entropy(output, data.species.long(), reduction='none')
    weights = data.weight / data.weight.mean()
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
    data = [
      ModelInput.Record(
        features=torch.randn(5),
        species=torch.tensor(i % 3),
        weight=torch.tensor(float(i + 1)),
      )
      for i in range(6)
    ]
    result = federate(MultiInputModel, agent_state, ModelInput=data)
    print(f"{name}: federate() => {list(result.params.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
