import argparse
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

  def __init__(self):
    super().__init__()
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

def datastore(target: str, gpu=None):
  if target == "local":
    iris = Iris.from_parquet(Path(__file__).with_name("iris.parquet"))
    return ifed.LocalDatastore(datasets=[iris, iris])
  return ifed.FederatedDatastore(server=target, population=os.environ.get("IFED_POPULATION", "/hive"), cardinality=2, gpu=gpu)

def main(argv: list) -> int:
  parser = argparse.ArgumentParser(description="Training with preprocessing, metrics, and device selection")
  parser.add_argument("server", nargs="?", default=os.environ.get("IFED_SERVER", "local"))
  parser.add_argument("--attach", metavar="TASK_ID")
  parser.add_argument("--no-wait", action="store_true", help="leave the remote task running")
  parser.add_argument("--optimizer", choices=["sgd", "adam", "adamw"], default="adamw")
  parser.add_argument("--device", choices=["auto", "cpu", "mps", "cuda"], default="auto")
  parser.add_argument("--gpu", action=argparse.BooleanOptionalAction, default=None)
  args = parser.parse_args(argv[1:])
  if args.server == "local" and (args.attach or args.no_wait):
    parser.error("--attach and --no-wait require a remote server")
  if args.server == "local" and args.gpu is not None:
    parser.error("--gpu selects remote agents; use --device for local execution")
  if args.server != "local" and args.device != "auto":
    parser.error("--device selects local execution; use --gpu/--no-gpu for remote agents")
  with ifed.submit(build(args.optimizer), datastore(args.server, args.gpu),
                   attach_to=args.attach, iterations=3, device=args.device,
                   cancel_on_exit=not args.no_wait) as task:
    print(f"task: {task.task_id}")
    if args.no_wait:
      return 0
    task.wait()
    state = task.result()
  assert state.round == 3 and state.params
  torch.save(state.params, Path(__file__).with_name("model.pt"))
  print("hits:", state.metrics.after_train("hits"))
  print("classes:", state.metrics.histogram("classes"))
  for name, tensor in (state.params or {}).items():
    print(name, tuple(tensor.shape))
  return 0

if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
