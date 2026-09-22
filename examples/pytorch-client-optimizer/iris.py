import argparse
import os
import sys
from pathlib import Path
from typing import Dict

import torch
import torch.nn as nn

import ifed
from ifed import (
  AggrState, Dataset, FedSgd, Float, Integer, InterState, Loss, Metrics, MetricsBundle, Output,
  Scores, ServerState, Target,
)

ITERATIONS = 3
LR = 0.1  # the client optimizer's, and the only learning rate in the run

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
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))

class Gradients(FedSgd):

  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(params=aggr_state.params, round=inter_state.round + 1,
                       metrics=aggr_state.metrics)

class ClientOptimizer:

  def __init__(self, net: nn.Module, lr: float):
    self.weights = {
      name: value.detach().clone().requires_grad_(True)
      for name, value in net.named_parameters() if value.requires_grad
    }
    self.optimizer = torch.optim.Adam(list(self.weights.values()), lr=lr)

  def apply(self, gradients: Dict[str, torch.Tensor]) -> Dict[str, torch.Tensor]:
    for name, tensor in self.weights.items():
      tensor.grad = gradients[name]
    self.optimizer.step()
    return {name: tensor.detach().clone() for name, tensor in self.weights.items()}

def source(data: Iris) -> Dict[str, torch.Tensor]:
  return {
    "x": torch.stack([
      data.sepal_length.tensor() / 8.0, data.sepal_width.tensor() / 4.5,
      data.petal_length.tensor() / 7.0, data.petal_width.tensor() / 2.5,
    ], dim=1),
    "species": data.species.tensor(),
  }

def accuracy(output: Output, target: Target) -> Scores:
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  return {"acc": hits / float(target.size(0))}

def build(net: nn.Module) -> ifed.Plan:
  return ifed.build_train(
    net=net,
    source=source,
    target="species",
    loss=Loss.cross_entropy,
    evaluate=ifed.Evaluate(accuracy, holdout=0.25),
    metrics=Metrics().register(avg=["acc"]),
    batch_size=None,
    strategy=Gradients(),
  )

def datastore(target: str):
  cardinality = 2
  if target == "local":
    iris = Iris.from_parquet(Path(__file__).with_name("iris.parquet"))
    return ifed.LocalDatastore(datasets=[iris] * cardinality)
  return ifed.FederatedDatastore(server=target, population=os.environ.get("IFED_POPULATION", "/hive"), cardinality=cardinality)

def norm(gradients: Dict[str, torch.Tensor]) -> float:
  return float(torch.stack([tensor.norm() for tensor in gradients.values()]).norm())

def save_client_state(path: Path, task_id: str, optimizer: ClientOptimizer, round: int) -> None:
  path.parent.mkdir(parents=True, exist_ok=True)
  temporary = path.with_suffix(".tmp.pt")
  torch.save({"task_id": task_id, "round": round,
              "weights": {name: value.detach().clone() for name, value in optimizer.weights.items()},
              "optimizer": optimizer.optimizer.state_dict()}, temporary)
  os.replace(temporary, path)

def main(argv: list) -> int:
  parser = argparse.ArgumentParser(description="Resumable sessions with a client-side Adam optimizer")
  parser.add_argument("server", nargs="?", default=os.environ.get("IFED_SERVER", "local"))
  parser.add_argument("--attach", metavar="TASK_ID")
  parser.add_argument("--iterations", type=int, default=ITERATIONS, help="total successful iterations")
  parser.add_argument("--keep-running", action="store_true", help="leave the remote session open")
  parser.add_argument("--state", type=Path, metavar="PATH",
                      default=Path(__file__).with_name("client-state.pt"), help="client state file")
  args = parser.parse_args(argv[1:])
  if args.iterations < 1:
    parser.error("--iterations must be positive")
  if args.attach and args.server == "local":
    parser.error("--attach requires a remote server")
  net = IrisNet()
  client_state = None
  if args.attach:
    client_state = torch.load(args.state, map_location="cpu", weights_only=True)
    if client_state["task_id"] != args.attach:
      parser.error("the saved state belongs to another task; pass its --state path")
    net.load_state_dict(client_state["weights"])
  optimizer = ClientOptimizer(net, lr=LR)
  applied_round = 0
  if client_state is not None:
    optimizer.optimizer.load_state_dict(client_state["optimizer"])
    applied_round = client_state["round"]
  with ifed.session(build(net), datastore(args.server), attach_to=args.attach,
                    cancel_on_exit=not args.keep_running) as run:
    print(f"task: {run.task_id}; client state: {args.state}")
    if client_state is None:
      save_client_state(args.state, run.task_id, optimizer, applied_round)
    state = run.result()
    while True:
      if state.round not in (applied_round, applied_round + 1):
        raise ValueError("server iteration and client state disagree; restore the matching state")
      if state.round > applied_round:
        gradient_norm = norm(state.params)
        optimizer.apply(state.params)
        applied_round = state.round
        save_client_state(args.state, run.task_id, optimizer, applied_round)
        print(f"iteration {run.iteration}: acc={state.metrics.after_train('acc'):.3f}, |grad|={gradient_norm:.4f}")
        if gradient_norm < 1e-4:
          break
      if applied_round >= args.iterations:
        break
      state = run.step(ServerState(
        params={name: value.detach().clone() for name, value in optimizer.weights.items()},
        round=applied_round, metrics=MetricsBundle(scalars={}, histograms={}),
      )).result()

  weights = {name: value.detach().clone() for name, value in optimizer.weights.items()}
  net.load_state_dict(weights)
  torch.save(net.state_dict(), Path(__file__).with_name("model.pt"))
  print(f"the trained model is here, not on the server: {len(optimizer.weights)} tensors")
  return 0

if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
