"""
Federated PyTorch Plan
======================
This file defines model architecture, server-side federated callbacks
(init / prepare / aggregate / finalize), dataset definitions, and federated
configuration.

The model class (a standard nn.Module) is TorchScript-compiled at
build time.
"""

import torch
import torch.nn as nn
from typing import Dict, NamedTuple

from ifed import Dataset, field, FederateConfig, Flow, Optimizer, EvalStage, load_params, dump_params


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
# Dataset definition
# ---------------------------------------------------------------------------

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)


# ---------------------------------------------------------------------------
# 1. Model definition — must be a single nn.Module subclass
# ---------------------------------------------------------------------------

class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)
    # Uncomment to track accuracy via evaluate():
    # self.register_buffer("acc_sum", torch.zeros(1))
    # self.register_buffer("n", torch.zeros(1))

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)
    # Uncomment if your evaluate() uses these buffers:
    # self.acc_sum.zero_()
    # self.n.zero_()

  def dump(self) -> AgentState:
    # If you compute metrics in evaluate(), pack them here:
    # accuracy = float((self.acc_sum / self.n.clamp_min(1.0)).item())
    # return AgentState(params=dump_params(self), metrics={"accuracy": accuracy})
    # The placeholder gives TorchScript a concrete value type for the dict.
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

  # Uncomment to compute metrics on a held-out test split.
  # `stage` is a bitmask from EvalStage (BEFORE_TRAIN / AFTER_EPOCH / AFTER_TRAIN).
  # Buffer updates here flow into dump()'s metrics dict.
  # def evaluate(self, data: Iris, stage: EvalStage) -> None:
  #   output = self.forward(data)
  #   pred = output.argmax(dim=-1)
  #   self.acc_sum += (pred == data.species.long()).sum().float()
  #   self.n += float(data.species.numel())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
        # Uncomment to dispatch evaluate() on a 20% test split after training.
        # evaluate=Flow.Train.Evaluate(
        #   stage=EvalStage.AFTER_TRAIN,
        #   dataset_frac=0.2,
        # ),
      ),
      batch_size=32,
    )


# ---------------------------------------------------------------------------
# 2. Federated callbacks: init -> prepare -> [federate] -> aggregate -> finalize
# ---------------------------------------------------------------------------

def init(model: SimpleModel) -> ServerState:
  """Return the initial server state. `model` is the scripted artifact loaded from model.pt."""
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Split the server state into (agent_state, inter_state)."""
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """Average agent states into a single aggregated state (FedAvg)."""
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Produce the next iteration's server state from aggregated + inter_state."""
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


# ---------------------------------------------------------------------------
# 3. Test function — executed by `ifed test <task>`
# ---------------------------------------------------------------------------

def test():
  """Quick smoke test: init -> prepare -> federate -> aggregate -> finalize."""
  from ifed import federate

  server_state = init(SimpleModel())
  print(f"init() => ServerState(round={server_state.round}, params={list(server_state.model_params.keys())})")

  agent_state, inter_state = prepare(server_state)
  print(f"prepare() => (agent.params: {list(agent_state.params.keys())}, inter: round={inter_state.round})")

  def run_agent(name: str) -> AgentState:
    n = 5
    dataset = [
      Iris.Record(
        sepal_length=torch.randn(1).squeeze(),
        sepal_width=torch.randn(1).squeeze(),
        petal_length=torch.randn(1).squeeze(),
        petal_width=torch.randn(1).squeeze(),
        species=torch.randint(0, 3, (1,)).squeeze(),
      )
      for _ in range(n)
    ]
    print(f"{name}: dataset = {n} samples")
    result = federate(SimpleModel, agent_state, Iris=dataset)
    print(f"{name}: federate() => params={list(result.params.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => params={list(aggr_state.params.keys())}")
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => ServerState(round={final_state.round})")


if __name__ == "__main__":
  test()
