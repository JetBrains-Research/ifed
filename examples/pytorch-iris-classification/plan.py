"""
Iris Classification — Federated PyTorch Plan
=============================================
Classifies Iris flowers into 3 species using a 2-layer MLP.
Demonstrates the basic federated learning workflow with FedAvg aggregation.
"""

import torch
import torch.nn as nn
# module scope, so it travels inside the compiled plan: the executor installs nothing
from tabulate import tabulate
from pathlib import Path
from typing import Dict, List, NamedTuple, Optional

from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, TrainEvaluate, EvalStage, EvalContext, MetricsBundle, load_params, dump_params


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
        evaluate=TrainEvaluate(
          stage=EvalStage.AFTER_TRAIN,
          dataset_frac=0.2,
        ),
      ),
      batch_size=32,
    )
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)
    # Per-iteration accuracy buffers — accumulated by evaluate(), zeroed in
    # load() (each round starts fresh), packed into the metrics dict by
    # dump(). register_buffer keeps these tensors agent-local: IFED's
    # federated state ships trainable parameters, so buffers stay out of
    # the agent's state upload and surface only via metrics.
    self.register_buffer("acc_sum", torch.zeros(1))
    self.register_buffer("n", torch.zeros(1))

  def load(self, state: AgentState) -> None:
    load_params(state.params)
    # Reset accuracy buffers at the start of each round.
    self.acc_sum.zero_()
    self.n.zero_()

  def dump(self) -> AgentState:
    # `float(...)` cast around `.item()` is required when packing into a
    # `Dict[str, float]` literal under TorchScript (it types `.item()` as
    # `number`, not `float`).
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

  # noinspection PyMethodMayBeStatic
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
  rows = [[k, list(v.shape)] for k, v in aggr_state.params.items()]
  print(tabulate(rows, headers=["Parameter", "Shape"], tablefmt="simple"))
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


if __name__ == "__main__":
  from ifed.player import play

  def make_iris(n=10):
    return [
      {
        "sepal_length": torch.randn(1).squeeze(),
        "sepal_width": torch.randn(1).squeeze(),
        "petal_length": torch.randn(1).squeeze(),
        "petal_width": torch.randn(1).squeeze(),
        "species": torch.randint(0, 3, (1,)).squeeze(),
      }
      for _ in range(n)
    ]

  play(__file__, datasets=[
    {"Iris": make_iris()},
    {"Iris": make_iris()},
  ])
