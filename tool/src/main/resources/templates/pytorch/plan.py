"""
Federated PyTorch Plan
======================
This file defines model architecture, server-side federated callbacks
(init / prepare / aggregate / finalize), dataset records, and federated
configuration.

The model class (a standard nn.Module) is TorchScript-compiled at
build time.
"""

import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import NewType, Optional

from ifed import field, FederateConfig, Loss, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


@dataclass
class ServerState:
  model_params: dict[str, torch.Tensor]
  round: int


@dataclass
class InterState:
  round: int


# ---------------------------------------------------------------------------
# Dataset record — class name convention: <DatasetName>Record
# ---------------------------------------------------------------------------

@dataclass
class IrisRecord:
  sepal_length: torch.Tensor = field()
  sepal_width: torch.Tensor = field()
  petal_length: torch.Tensor = field()
  petal_width: torch.Tensor = field()
  species: int = field()


# Virtual dataset (transformer) — @classmethod make() with a base record arg.
# Return None to filter out a record. Use cls.xxx for state across calls.
#
# @dataclass
# class TransformedRecord:
#   features: torch.Tensor = field(shape=[4])  # 4-element vector per record
#   label: int = field()                       # scalar per record
#
#   accepted: int = 0  # state: persists across calls
#
#   @classmethod
#   def make(cls, r: IrisRecord) -> "Optional[TransformedRecord]":
#     if r.sepal_length.item() < 0:
#       return None  # filter out this record
#     cls.accepted += 1
#     return cls(
#       features=torch.stack([r.sepal_length, r.sepal_width, r.petal_length, r.petal_width]),
#       label=r.species,
#     )
#
# Virtual dataset (generator) — @classmethod make() with no args.
# Return None to stop generating. Use cls.xxx for state (counter, limit).
#
# @dataclass
# class SyntheticRecord:
#   x: torch.Tensor = field(shape=[4])  # 4-element vector per record
#   label: torch.Tensor = field()      # scalar per record
#
#   counter: int = 0   # state
#   limit: int = 200   # state
#
#   @classmethod
#   def make(cls) -> "Optional[SyntheticRecord]":
#     if cls.counter >= cls.limit:
#       return None  # stop generating
#     cls.counter += 1
#     return cls(
#       x=torch.randn(4),              # must match field(shape=[4])
#       label=torch.randint(0, 3, ()), # scalar tensor
#     )

# Multi-dataset — inputs and target can come from different record classes.
# Datasets are truncated to the smallest size and horizontally concatenated.
#
# @dataclass
# class FeaturesRecord:
#   x: torch.Tensor = field(shape=[4])
#
# @dataclass
# class LabelsRecord:
#   label: int = field()
#
# def federate_config() -> FederateConfig:
#   return FederateConfig(
#     inputs=[FeaturesRecord.x],
#     target=LabelsRecord.label,
#     loss=Loss.CrossEntropy(),
#     optimizer=Optimizer.Sgd(lr=0.01),
#   )


# ---------------------------------------------------------------------------
# 1. Model definition — must be a single nn.Module subclass
# ---------------------------------------------------------------------------

class SimpleModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  # Uncomment to use a custom loss function. Overrides loss function from federate_config 
  # def loss(self, inputs: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
  #   output = self.forward(inputs)
  #   ce = torch.nn.functional.cross_entropy(output, target)
  #   reg = 0.01 * self.fc1.weight.norm()
  #   return ce + reg


# ---------------------------------------------------------------------------
# 2. Federated training configuration (agent-side)
# ---------------------------------------------------------------------------

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[IrisRecord.sepal_length, IrisRecord.sepal_width,
            IrisRecord.petal_length, IrisRecord.petal_width],
    target=IrisRecord.species,
    loss=Loss.CrossEntropy(),
    optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
    local_epochs=1,
    batch_size=32,
  )


# ---------------------------------------------------------------------------
# 3. Federated callbacks: init → prepare → [federate] → aggregate → finalize
# ---------------------------------------------------------------------------

def init() -> ServerState:
  """Return the initial server state."""
  model = SimpleModel()
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Split the server state into (agent_state, inter_state)."""
  return (
    AgentState(server_state.model_params),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """Average agent states into a single aggregated state (FedAvg)."""
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Produce the next iteration's server state from aggregated + inter_state."""
  return ServerState(
    model_params=dict(aggr_state),
    round=inter_state.round + 1,
  )


# ---------------------------------------------------------------------------
# 4. Test function — executed by `ifed test <task>`
# ---------------------------------------------------------------------------

def test():
  """Quick smoke test: init -> prepare -> federate -> aggregate -> finalize."""
  from ifed import federate

  server_state = init()
  print(f"init() => ServerState(round={server_state.round}, params={list(server_state.model_params.keys())})")

  agent_state, inter_state = prepare(server_state)
  print(f"prepare() => (agent: {list(agent_state.keys())}, inter: round={inter_state.round})")

  config = federate_config()

  def run_agent(name: str) -> AgentState:
    n = 5
    dataset = [
      IrisRecord(
        sepal_length=torch.randn(1).squeeze(),
        sepal_width=torch.randn(1).squeeze(),
        petal_length=torch.randn(1).squeeze(),
        petal_width=torch.randn(1).squeeze(),
        species=int(torch.randint(0, 3, (1,)).item()),
      )
      for _ in range(n)
    ]
    print(f"{name}: dataset = {n} samples")
    result = federate(SimpleModel, agent_state, config, Iris=dataset)
    print(f"{name}: federate() => {list(result.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => {list(aggr_state.keys())}")
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => ServerState(round={final_state.round})")


if __name__ == "__main__":
  test()
