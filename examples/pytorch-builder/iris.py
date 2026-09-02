"""Iris classification through `build_train`: a plain nn.Module, a source() and a loss.

Run it as `uv run python iris.py [target]`, where target is "local" (train here on
iris.parquet), "prod", "stgn" or a base URL (submit to that driver).

The floor is three arguments:

    plan = ifed.build_train(net=IrisNet(), source=Iris, loss=ifed.Loss.cross_entropy)

Everything past that line is optional. This file turns each option on once, so the whole
ladder is visible in one place; drop any of them and the plan still runs.
"""

import os
import sys
from pathlib import Path

import torch
import torch.nn as nn

import ifed
from ifed import (
  AggrState, Dataset, FedAvg, Float, Integer, InterState, Metrics, Optimizer, Output, Rows,
  Scores, ServerState, Target,
)


class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class IrisNet(nn.Module):
  """An ordinary net: no IFED base class, no phases, no metrics, nothing to unlearn."""

  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(5, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))


def source(data: Iris) -> Rows:
  """The columns the round trains on. `source=Iris` gets `data.tensors()` without this."""
  out = data.tensors()
  # a column of your own is just another entry; name it in features= to have the net read it
  out["petal_area"] = data.petal_length.tensor() * data.petal_width.tensor()
  return out


def loss(output: Output, target: Target) -> torch.Tensor:
  """`ifed.Loss.cross_entropy` is this exact function; write your own when it is not."""
  return torch.nn.functional.cross_entropy(output, target.long())


def evaluate(output: Output, target: Target, data: Rows) -> Scores:
  """Measured on the held-out rows. Drop `data` when output and target are enough."""
  labels = target.long()
  hits = float((output.argmax(dim=1) == labels).sum().item())
  out: Scores = {
    "acc": hits / float(target.size(0)),
    "hits": hits,
    "petal": float(data["petal_area"].mean().item()),
    # a list of numbers is a histogram: bin counts, added up across agents
    "classes": [float((labels == c).sum().item()) for c in range(3)],
  }
  return out


class Rounds(FedAvg):
  """A strategy is an ordinary object: subclass one and override the phase you want."""

  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    state = super().finalize(aggr_state, inter_state)
    print(f"round {state.round}: acc={state.metrics.after_train('acc'):.3f}")
    return state


def build() -> ifed.Plan:
  # every name evaluate() records is registered once, with how it reduces across agents
  metrics = (Metrics()
             .register_avg("acc")
             .register_sum("hits")
             .register_max("petal")
             .register_histogram("classes", edges=[0.0, 1.0, 2.0, 3.0]))
  return ifed.build_train(
    net=IrisNet(),
    source=source,
    target="species",
    features=["sepal_length", "sepal_width", "petal_length", "petal_width", "petal_area"],
    loss=loss,
    evaluate=ifed.Evaluate(evaluate, holdout=0.2),
    metrics=metrics,
    batch_size=32,
    strategy=Rounds(optimizer=Optimizer.Sgd(lr=0.05, momentum=0.9), local_epochs=2),
  )


def datastore(target: str):
  """Where the data is: "local" is this machine's parquet, anything else is a server's agents."""
  if target == "local":
    # One file per agent, so listing it twice is what makes two agents.
    iris = ifed.ParquetDataset("Iris", path=str(Path(__file__).with_name("iris.parquet")))
    return ifed.LocalDatastore(datasets=[iris, iris])
  return ifed.FederatedDatastore(server=target, population="/hive", cardinality=2)


def main(argv: list) -> int:
  target = argv[1] if len(argv) > 1 else os.environ.get("IFED_SERVER", "prod")
  # Leaving the `with` block stops the task and deletes the scratch dir it compiled in.
  with ifed.submit(build(), datastore(target), iterations=3) as task:
    task.wait()
    state = task.result()
  print("hits:", state.metrics.after_train("hits"))
  print("classes:", state.metrics.histogram("classes"))
  for name, tensor in (state.params or {}).items():
    print(name, tuple(tensor.shape))
  return 0


if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
