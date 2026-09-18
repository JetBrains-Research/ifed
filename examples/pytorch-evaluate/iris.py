"""Scoring a net through `build_evaluate`: every agent measures its own rows, nothing trains.

Run it as `uv run python iris.py [target]`, where target is "local" (train and measure on
iris.parquet here), "prod", "stgn" or a base URL (submit to that driver).

The evaluation plan:

    plan = ifed.build_evaluate(net=IrisNet(), source=Iris, target="species", evaluate=accuracy,
                               metrics=ifed.Metrics().register(avg=["acc"]))

The weights measured are the ones `net=` carries into model.pt, so this script trains first
and loads the result into the net: a measuring round sends no parameters and aggregates none,
which is what makes every agent score exactly those weights.
"""

import os
import sys
from pathlib import Path
from typing import Dict

import torch
import torch.nn as nn

import ifed
from ifed import (
  Dataset, FedAvg, Float, Integer, Loss, MulticlassMetrics, Optimizer, Output,
  Scores, Target, multiclass_metrics,
)

CLASSES = 3


class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class IrisNet(nn.Module):
  """The net under measurement: an ordinary nn.Module, the same one build_train trains."""

  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, CLASSES)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))



def accuracy(output: Output, target: Target) -> Scores:
  """What a measuring round produces: one score per agent, pooled under the name it returns."""
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  out: Scores = {"acc": hits / float(target.size(0))}
  return out


def train(store) -> Dict[str, torch.Tensor]:
  """FedAvg over five rounds, scoring nothing: the weights come back in `state.params`."""
  plan = ifed.build_train(
    net=IrisNet(),
    source=Iris, target="species",
    loss=Loss.cross_entropy,
    strategy=FedAvg(optimizer=Optimizer.Sgd(lr=0.05, momentum=0.9), local_epochs=5),
  )
  with ifed.submit(plan, store, iterations=5) as task:
    task.wait()
    state = task.result()
  print(f"trained:  loss={state.metrics.scalars['loss']:.3f} -- a training round reports its own")
  return state.params


def measure(params: Dict[str, torch.Tensor], store):
  """One round, no gradient: the net carries the trained weights, so every agent scores those."""
  net = IrisNet()
  net.load_state_dict(params)
  plan = ifed.build_evaluate(
    net=net,
    source=Iris, target="species",
    # the function itself, not Evaluate(fn, holdout=...): nothing schedules a measuring round
    evaluate=accuracy,
    # a typed accumulator adds `n` and the per-class tallies on top of the score
    metrics=MulticlassMetrics(CLASSES).register(avg=["acc"]),
  )
  # no iteration count: nothing carries forward, so a second round would measure the same weights
  with ifed.submit(plan, store) as task:
    task.wait()
    return task.result()


def datastore(target: str):
  """Where the data is: "local" is this machine's parquet, anything else is a server's agents."""
  if target == "local":
    # One file per agent, so listing it twice is what makes two agents.
    iris = Iris.from_parquet(Path(__file__).with_name("iris.parquet"))
    return ifed.LocalDatastore(datasets=[iris, iris])
  return ifed.FederatedDatastore(server=target, population="/hive", cardinality=2)


def main(argv: list) -> int:
  target = argv[1] if len(argv) > 1 else os.environ.get("IFED_SERVER", "prod")
  store = datastore(target)
  state = measure(train(store), store)
  scalars = state.metrics.scalars
  print(f"measured: acc={scalars['acc']:.3f} over n={scalars['n']:.0f} rows -- every row held, "
        f"under the plain name accuracy() returned")
  derived = multiclass_metrics(state.metrics, CLASSES)
  for name in ("accuracy", "macro_precision", "macro_recall", "macro_f1"):
    print(f"  {name}: {derived.scalars[name]:.3f}")
  # the round takes no gradient and carries no parameters, so it reports neither
  print(f"loss reported: {'loss' in scalars}, parameters returned: {state.params}")
  return 0


if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
