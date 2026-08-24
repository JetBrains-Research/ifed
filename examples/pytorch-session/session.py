"""Iris classification driven one iteration at a time, local or federated.

Run it as `uv run python session.py [target]`, where target is "local" (step here on
iris.parquet), "prod", "stgn" or a base URL (open a client-driven task on that driver).
"""

import os
import sys
from pathlib import Path
from typing import Dict, NamedTuple, Optional

import torch
import torch.nn as nn

import ifed
from ifed import (
  Dataset, FederatedModel, Float, Flow, Integer, Optimizer, dump_params, load_params,
)

# Stop once the aggregated weights move less than this, or after this many iterations.
TOLERANCE = 0.02
MAX_ITERATIONS = 6


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9)),
      batch_size=32,
    )
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def load(self, state: AgentState) -> None:
    load_params(state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params())

  def source(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.cat([
      data['sepal_length'].unsqueeze(1),
      data['sepal_width'].unsqueeze(1),
      data['petal_length'].unsqueeze(1),
      data['petal_width'].unsqueeze(1),
    ], dim=1)
    return self.fc2(torch.relu(self.fc1(x)))

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['species'].long())


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)


def prepare(server_state: ServerState):
  return AgentState(params=server_state.model_params), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AgentState:
  return AgentState(params={
    key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0].params
  })


def finalize(aggr_state: AgentState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=aggr_state.params, round=inter_state.round + 1)


def datastore(target: str):
  """Where the data is: "local" is this machine's parquet, anything else is a server's agents."""
  if target == "local":
    # One file per agent, so listing it twice is what makes two agents.
    iris = ifed.ParquetDataset("Iris", path=str(Path(__file__).with_name("iris.parquet")))
    return ifed.LocalDatastore(datasets=[iris, iris])
  return ifed.FederatedDatastore(server=target, population="/hive", cardinality=2)


def movement(previous: Optional[ServerState], current: ServerState) -> Optional[float]:
  """How far the aggregated weights moved, which is what the loop below decides on."""
  if previous is None or previous.model_params is None:
    return None
  return max(
    (current.model_params[key] - tensor).abs().max().item()
    for key, tensor in previous.model_params.items()
  )


def main(argv: list) -> int:
  plan = ifed.Plan(
    model=IrisClassifier,
    init=init,
    prepare=prepare,
    aggregate=aggregate,
    finalize=finalize,
  )

  target = argv[1] if len(argv) > 1 else os.environ.get("IFED_SERVER", "prod")
  # No iteration count: the loop below is the schedule, and close() ends the task.
  with ifed.session(plan, datastore(target)) as run:
    state = None
    for _ in range(MAX_ITERATIONS):
      previous, state = state, run.step(state)
      delta = movement(previous, state)
      print(f"iteration {run.iteration}: round={state.round}, movement="
            f"{'-' if delta is None else f'{delta:.4f}'}")
      if delta is not None and delta < TOLERANCE:
        print(f"converged: weights moved less than {TOLERANCE}")
        break

  for name, tensor in (state.model_params or {}).items():
    print(name, tuple(tensor.shape))
  return 0


if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
