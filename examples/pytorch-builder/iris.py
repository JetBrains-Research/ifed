import argparse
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

  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc1 = nn.Linear(5, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))

def source(data: Iris) -> Rows:
  out = data.tensors()
  valid = out["petal_width"] > 0
  out = {name: values[valid] for name, values in out.items()}
  out["petal_area"] = out["petal_length"] * out["petal_width"]
  out["x"] = torch.stack([
    out["sepal_length"], out["sepal_width"], out["petal_length"], out["petal_width"],
    out["petal_area"],
  ], dim=1)
  return out

def loss(output: Output, target: Target) -> torch.Tensor:
  return torch.nn.functional.cross_entropy(output, target.long())

def evaluate(output: Output, target: Target, data: Rows) -> Scores:
  labels = target.long()
  hits = float((output.argmax(dim=1) == labels).sum().item())
  out: Scores = {
    "acc": hits / float(target.size(0)),
    "hits": hits,
    "petal": float(data["petal_area"].mean().item()),
    "classes": [float((labels == c).sum().item()) for c in range(3)],
  }
  return out

class Rounds(FedAvg):

  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    state = super().finalize(aggr_state, inter_state)
    print(f"round {state.round}: acc={state.metrics.after_train('acc'):.3f}")
    return state

def build(optimizer="sgd") -> ifed.Plan:
  optimizers = {
    "sgd": Optimizer.Sgd(lr=0.05, momentum=0.9),
    "adam": Optimizer.Adam(lr=0.01),
    "adamw": Optimizer.AdamW(lr=0.01, weight_decay=0.01),
  }
  metrics = Metrics().register(
    avg=["acc"], sum=["hits"], max=["petal"], histogram={"classes": [0.0, 1.0, 2.0, 3.0]},
  )
  return ifed.build_train(
    net=IrisNet(),
    source=source,
    target="species",
    loss=loss,
    evaluate=ifed.Evaluate(evaluate, holdout=0.2),
    metrics=metrics,
    batch_size=32,
    strategy=Rounds(optimizer=optimizers[optimizer], local_epochs=2),
  )

def datastore(options):
  if options.server is None:
    iris = Iris.from_parquet(Path(__file__).with_name("iris.parquet"))
    return ifed.LocalDatastore(datasets=[iris] * options.cardinality)
  return ifed.FederatedDatastore(**options)

def main(argv: list) -> int:
  parser = argparse.ArgumentParser(description="Training with preprocessing, metrics, and device selection")
  parser.set_defaults(population="/hive", iterations=3)
  parser.add_argument("--no-wait", action="store_true", help="leave the remote task running")
  parser.add_argument("--optimizer", choices=["sgd", "adam", "adamw"], default="adamw")
  return ifed.cli.run(execute, parser=parser, argv=argv[1:])


def execute(args):
  if args.no_wait:
    if args.ifed.datastore.server is None:
      raise ValueError("--no-wait requires a remote server")
    args.ifed.submit.cancel_on_exit = False
  with ifed.submit(build(args.optimizer), datastore(args.ifed.datastore), **args.ifed.submit) as task:
    print(f"task: {task.task_id}")
    if args.no_wait:
      return 0
    state = task.result()
  assert state.params
  torch.save(state.params, Path(__file__).with_name("model.pt"))
  print("hits:", state.metrics.after_train("hits"))
  print("classes:", state.metrics.histogram("classes"))
  for name, tensor in (state.params or {}).items():
    print(name, tuple(tensor.shape))
  return 0

if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
