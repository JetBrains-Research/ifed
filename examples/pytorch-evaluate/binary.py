from pathlib import Path
import json

import torch
from torch import nn
import ifed
from ifed import classification_metrics
from ifed.server import push_metrics
from iris import Iris


def source(data: Iris) -> ifed.Rows:
  x = torch.stack([data.sepal_length.tensor(), data.sepal_width.tensor(),
    data.petal_length.tensor(), data.petal_width.tensor()], dim=1)
  return {"x": (x - x.mean(0)) / (x.std(0) + 1e-6), "label": (data.species.tensor() == 2).float()}


class BinaryNet(nn.Module):
  def __init__(self):
    super().__init__()
    self.layers = nn.Sequential(nn.Linear(4, 8), nn.ReLU(), nn.Linear(8, 1))

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.layers(x).squeeze(-1)


def evaluate(output: ifed.Output, target: ifed.Target) -> ifed.Scores:
  return {}


class Reporting(ifed.FedAvg):
  def finalize(self, aggr_state: ifed.AggrState, inter_state: ifed.InterState) -> ifed.ServerState:
    state = super().finalize(aggr_state, inter_state)
    metrics = state.metrics + classification_metrics(state.metrics)
    push_metrics(metrics)
    return state._replace(metrics=metrics)


def run(store, backend=None):
  plan = ifed.build_train(net=BinaryNet(), source=source, target="label", loss=ifed.Loss.bce,
    evaluate=ifed.Evaluate(evaluate, holdout=0.3,
      at=ifed.EvalStage.BEFORE_TRAIN | ifed.EvalStage.AFTER_EPOCH | ifed.EvalStage.AFTER_TRAIN),
    metrics=ifed.BinaryMetrics(auc_bins=16),
    strategy=Reporting(optimizer=ifed.Optimizer.Adam(lr=0.01), local_epochs=2))
  with ifed.submit(plan, store, iterations=2, metrics=backend) as task:
    state = task.wait().result()
    if task.metrics_url:
      print("metrics:", task.metrics_url)
  positive = state.metrics.histogram("roc_pos")
  negative = state.metrics.histogram("roc_neg")
  assert len(positive) == len(negative) == 16
  assert sum(positive) + sum(negative) > 0
  Path(__file__).with_name("roc.json").write_text(json.dumps({"positive": positive, "negative": negative}))
  print("binary metrics:", state.metrics.scalars)
