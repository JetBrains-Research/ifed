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


class Weights(Dataset):
  w = Float[4]


def generate_weights() -> Weights:
  w = torch.ones(1, 4)
  return Weights(w=w)


class Features(Dataset):
  features = Float[4]
  label = Int


def to_features(iris: Iris, weights: Weights) -> Features:
  raw = torch.stack([iris.sepal_length, iris.sepal_width, iris.petal_length, iris.petal_width], dim=1)
  features = raw * weights.w
  return Features(features=features, label=iris.species)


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
    dataset = [
      Features.Record(features=torch.randn(4), label=torch.tensor(i % 3))
      for i in range(10)
    ]
    result = federate(FeatureModel, agent_state, Features=dataset)
    print(f"{name}: federate() => {list(result.params.keys())}")
    return result

  a1 = run_agent("agent 1")
  a2 = run_agent("agent 2")
  aggr = aggregate([a1, a2])
  final = finalize(aggr, inter_state)
  print(f"finalize() => round={final.round}")


if __name__ == "__main__":
  test()
