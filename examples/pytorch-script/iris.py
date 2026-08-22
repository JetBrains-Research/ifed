"""Iris classification run from a plain Python script: the same plan, local or federated.

Run it as `uv run python iris.py [target]`, where target is "local" (train here on
iris.parquet), "prod", "stgn" or a base URL (submit to that driver).
"""

import os
import sys
from pathlib import Path
from typing import Dict, List, NamedTuple, Optional

import torch
import torch.nn as nn

import ifed
from ifed import (
  Dataset, EvalContext, EvalStage, FederatedModel, Float, Flow, Integer, MetricsBundle,
  Optimizer, TrainEvaluate, dump_params, load_params,
)


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle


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
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
        evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2),
      ),
      batch_size=32,
    )
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)
    # Accuracy buffers stay agent-local: only trainable parameters are uploaded.
    self.register_buffer("acc_sum", torch.zeros(1))
    self.register_buffer("n", torch.zeros(1))

  def load(self, state: AgentState) -> None:
    load_params(state.params)
    self.acc_sum.zero_()
    self.n.zero_()

  def dump(self) -> AgentState:
    accuracy = float((self.acc_sum / self.n.clamp_min(1.0)).item())
    hist: Dict[str, List[float]] = {}
    return AgentState(
      params=dump_params(),
      metrics=MetricsBundle(scalars={"accuracy": accuracy}, histograms=hist),
    )

  def source(self, data: Iris) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.cat([
      data['sepal_length'].unsqueeze(1),
      data['sepal_width'].unsqueeze(1),
      data['petal_length'].unsqueeze(1),
      data['petal_width'].unsqueeze(1),
    ], dim=1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['species'].long())

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None:
    pred = output.argmax(dim=-1)
    self.acc_sum += (pred == data['species'].long()).sum().float()
    self.n += float(data['species'].numel())


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics=MetricsBundle(scalars={}, histograms={}),
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=aggr_state.params, round=inter_state.round + 1)


def datastore(target: str):
  """Where the data is: "local" is this machine's parquet, anything else is a server's agents."""
  if target == "local":
    # One file per agent, so listing it twice is what makes two agents.
    iris = ifed.ParquetDataset("Iris", path=str(Path(__file__).with_name("iris.parquet")))
    return ifed.LocalDatastore(datasets=[iris, iris])
  return ifed.FederatedDatastore(server=target, population="/hive", cardinality=2)


def main(argv: list) -> int:
  plan = ifed.Plan(
    model=IrisClassifier,
    init=init,
    prepare=prepare,
    aggregate=aggregate,
    finalize=finalize,
  )

  target = argv[1] if len(argv) > 1 else os.environ.get("IFED_SERVER", "prod")
  store = datastore(target)
  # The `with` block deletes the scratch directory the plan was compiled in; a remote task is
  # untouched by it, and task.cancel() is what stops that.
  with ifed.submit(plan, store, iterations=3) as task:
    task.wait()
    state = task.result()
  for name, tensor in (state.model_params or {}).items():
    print(name, tuple(tensor.shape))
  return 0


if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
