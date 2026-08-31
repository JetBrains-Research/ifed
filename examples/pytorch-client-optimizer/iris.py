"""Iris with the optimizer on the client: `step()` returns gradients, `torch.optim` applies them.

Run it as `uv run python iris.py [target]`, where target is "local" (step here on iris.parquet),
"prod", "stgn" or a base URL (open a client-driven task on that driver).

The strategy is FedSGD without its server-side step, so what comes back each iteration is the
averaged gradient. The weights, the optimizer and its moments live in this script.
"""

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

# Stop once the held-out accuracy clears this, or after this many iterations.
TARGET_ACC = 0.90
MAX_ITERATIONS = 30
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
  """FedSGD minus its step: finalize hands the averaged gradient on untouched."""

  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    # params is the wire slot: gradients travel out in it, and stepped weights back in
    return ServerState(params=aggr_state.params, round=inter_state.round + 1,
                       metrics=aggr_state.metrics)


class ClientOptimizer:
  """The weights and the optimizer moments no server holds."""

  def __init__(self, net: nn.Module, lr: float):
    self.weights = {
      name: value.detach().clone().requires_grad_(True)
      for name, value in net.named_parameters() if value.requires_grad
    }
    self.optimizer = torch.optim.Adam(list(self.weights.values()), lr=lr)

  def apply(self, gradients: Dict[str, torch.Tensor]) -> Dict[str, torch.Tensor]:
    """One optimizer step over an iteration's gradients, and the weights it landed on."""
    for name, tensor in self.weights.items():
      tensor.grad = gradients[name]
    self.optimizer.step()
    return {name: tensor.detach().clone() for name, tensor in self.weights.items()}


def source(data: Iris) -> Dict[str, torch.Tensor]:
  """One optimizer step per iteration, so the features are scaled to help it along."""
  return {
    "sepal_length": data.sepal_length.tensor() / 8.0,
    "sepal_width": data.sepal_width.tensor() / 4.5,
    "petal_length": data.petal_length.tensor() / 7.0,
    "petal_width": data.petal_width.tensor() / 2.5,
    "species": data.species.tensor(),
  }


def accuracy(output: Output, target: Target) -> Scores:
  """Measured on the held-out rows with the weights this iteration was handed."""
  hits = float((output.argmax(dim=1) == target.long()).sum().item())
  return {"acc": hits / float(target.size(0))}


def build(net: nn.Module) -> ifed.Plan:
  return ifed.build_train(
    net=net,
    source=source,
    target="species",
    loss=Loss.cross_entropy,
    evaluate=ifed.Evaluate(accuracy, holdout=0.25),
    metrics=Metrics().register_avg("acc"),
    # one full batch, so an iteration's gradient is the dataset's, not a sum over batches
    batch_size=None,
    strategy=Gradients(),
  )


def datastore(target: str):
  """Where the data is: "local" is this machine's parquet, anything else is a server's agents."""
  cardinality = 2
  if target == "local":
    # One file per agent, so listing it twice is what makes two agents.
    iris = ifed.ParquetDataset("Iris", path=str(Path(__file__).with_name("iris.parquet")))
    return ifed.LocalDatastore(datasets=[iris] * cardinality)
  return ifed.FederatedDatastore(server=target, population="/hive", cardinality=cardinality)


def norm(gradients: Dict[str, torch.Tensor]) -> float:
  return float(torch.stack([tensor.norm() for tensor in gradients.values()]).norm())


def main(argv: list) -> int:
  target = argv[1] if len(argv) > 1 else os.environ.get("IFED_SERVER", "prod")
  net = IrisNet()
  # build_train seeds round zero from this same net, so the two sides start on equal weights
  optimizer = ClientOptimizer(net, lr=LR)

  with ifed.session(build(net), datastore(target)) as run:
    state = None
    for _ in range(MAX_ITERATIONS):
      state = run.step(state)
      acc = state.metrics.after_train("acc")
      weights = optimizer.apply(state.params)
      print(f"iteration {run.iteration}: acc={acc:.3f}, |grad|={norm(state.params):.4f}")
      if acc >= TARGET_ACC:
        print(f"done: held-out accuracy reached {TARGET_ACC:.0%}")
        break
      # what the next iteration trains from: the weights this script just stepped, and no
      # numbers -- the ones above belong to the round that produced them
      state = ServerState(params=weights, round=state.round,
                          metrics=MetricsBundle(scalars={}, histograms={}))
    else:
      print(f"stopped at the {MAX_ITERATIONS}-iteration cap")

  print(f"the trained model is here, not on the server: {len(optimizer.weights)} tensors")
  return 0


if __name__ == "__main__":
  raise SystemExit(main(sys.argv))
