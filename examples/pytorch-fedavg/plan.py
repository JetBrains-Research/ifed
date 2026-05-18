"""
Server-Side Adam Optimizer — Federated PyTorch Plan
====================================================
Agents train locally with vanilla SGD. The server applies Adam to the
pseudo-gradient (difference between pre-round and averaged post-round
params) during finalization, preserving adaptive learning rate state
across iterations.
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
  m: Dict[str, torch.Tensor]
  v: Dict[str, torch.Tensor]
  round: int


class InterState(NamedTuple):
  old_params: Dict[str, torch.Tensor]
  m: Dict[str, torch.Tensor]
  v: Dict[str, torch.Tensor]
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
        optimizer=Optimizer.Sgd(lr=0.001),
        local_epochs=3,
      ),
      batch_size=16,
    )


def _zeros_like_params(params: Dict[str, torch.Tensor]) -> Dict[str, torch.Tensor]:
  return {k: torch.zeros_like(v) for k, v in params.items()}


def init(model: DeeperClassifier) -> ServerState:
  params = model.state_dict()
  return ServerState(
    model_params=params,
    m=_zeros_like_params(params),
    v=_zeros_like_params(params),
    round=0,
  )


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(
      old_params=server_state.model_params,
      m=server_state.m,
      v=server_state.v,
      round=server_state.round,
    ),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )


_SERVER_LR = 0.01
_BETA1 = 0.9
_BETA2 = 0.999
_EPS = 1e-8


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  t = inter_state.round + 1
  new_m: Dict[str, torch.Tensor] = {}
  new_v: Dict[str, torch.Tensor] = {}
  new_params: Dict[str, torch.Tensor] = {}

  for k in aggr_state.params:
    delta = inter_state.old_params[k] - aggr_state.params[k]

    new_m[k] = _BETA1 * inter_state.m[k] + (1 - _BETA1) * delta
    new_v[k] = _BETA2 * inter_state.v[k] + (1 - _BETA2) * delta ** 2

    m_hat = new_m[k] / (1 - _BETA1 ** t)
    v_hat = new_v[k] / (1 - _BETA2 ** t)

    new_params[k] = inter_state.old_params[k] - _SERVER_LR * m_hat / (v_hat.sqrt() + _EPS)

  return ServerState(model_params=new_params, m=new_m, v=new_v, round=t)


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
  print(f"finalize() => round={final_state.round}, m keys={list(final_state.m.keys())}")


if __name__ == "__main__":
  test()
