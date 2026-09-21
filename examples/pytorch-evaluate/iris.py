import argparse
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

  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, CLASSES)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))

def accuracy(output: Output, target: Target) -> Scores:
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  out: Scores = {"acc": hits / float(target.size(0))}
  return out

def train(store) -> Dict[str, torch.Tensor]:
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
  net = IrisNet()
  net.load_state_dict(params)
  plan = ifed.build_evaluate(
    net=net,
    source=Iris, target="species",
    evaluate=accuracy,
    metrics=MulticlassMetrics(CLASSES).register(avg=["acc"]),
  )
  with ifed.submit(plan, store) as task:
    task.wait()
    return task.result()

def datastore(target: str):
  if target == "local":
    iris = Iris.from_parquet(Path(__file__).with_name("iris.parquet"))
    return ifed.LocalDatastore(datasets=[iris, iris])
  return ifed.FederatedDatastore(server=target, population=os.environ.get("IFED_POPULATION", "/hive"), cardinality=2)

def main(argv: list) -> int:
  parser = argparse.ArgumentParser()
  parser.add_argument("server", nargs="?", default=os.environ.get("IFED_SERVER", "local"))
  parser.add_argument("--metrics", choices=["trackio"])
  args = parser.parse_args(argv[1:])
  if args.server == "local" and args.metrics:
    parser.error("--metrics requires a server")
  store = datastore(args.server)
  state = measure(train(store), store)
  scalars = state.metrics.scalars
  print(f"measured: acc={scalars['acc']:.3f} over n={scalars['n']:.0f} rows -- every row held, "
        f"under the plain name accuracy() returned")
  derived = multiclass_metrics(state.metrics, CLASSES)
  for name in ("accuracy", "macro_precision", "macro_recall", "macro_f1"):
    print(f"  {name}: {derived.scalars[name]:.3f}")
  print(f"loss reported: {'loss' in scalars}, parameters returned: {state.params}")
  assert state.params is None and "loss" not in scalars
  from binary import run
  run(store, args.metrics)
  return 0

if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
