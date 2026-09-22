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

def main(argv: list) -> int:
  target = argv[1] if len(argv) > 1 else os.environ.get("IFED_SERVER", "local")
  net = IrisNet()
  optimizer = ClientOptimizer(net, lr=LR)

  with ifed.session(build(net), datastore(target)) as run:
    state = None
    for _ in range(ITERATIONS):
      state = run.step(state).result()
      acc = state.metrics.after_train("acc")
      gradient_norm = norm(state.params)
      weights = optimizer.apply(state.params)
      print(f"iteration {run.iteration}: acc={acc:.3f}, |grad|={norm(state.params):.4f}")
      state = ServerState(params=weights, round=state.round,
                          metrics=MetricsBundle(scalars={}, histograms={}))
      if gradient_norm < 1e-4:
        break

  net.load_state_dict(state.params)
  torch.save(net.state_dict(), Path(__file__).with_name("model.pt"))
  print(f"the trained model is here, not on the server: {len(optimizer.weights)} tensors")
  return 0

if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
