"""
Dataset Generator + Federated ROC — Federated PyTorch Plan
==========================================================
Demonstrates generator data: agents produce synthetic training data
on-the-fly in source() without any physical dataset. Also demonstrates
the federated ROC curve: a single-logit BinaryClassifier with
BinaryMetrics(auc_bins=...) accumulates a per-stage score histogram that
sums element-wise across agents; export() reads the pooled histogram from
state.metrics.histograms to write the ROC curve points.
"""

import json
import math
import os
import torch
import torch.nn as nn
from pathlib import Path
from typing import Dict, List, NamedTuple, Optional

from ifed import (
  FederatedModel, Flow, Optimizer, TrainEvaluate, EvalStage, EvalContext,
  BinaryMetrics, MetricsBundle, aggregate_metrics, classification_metrics,
  weighted_fedavg, load_params, dump_params,
)


AUC_BINS = 16
FINAL_STAGE = "after_train_"


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle
  round: int


class InterState(NamedTuple):
  round: int


class BinaryClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.01),
        local_epochs=1,
        evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2),
      ),
      batch_size=16,
    )
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 1)
    self.metrics = BinaryMetrics(auc_bins=AUC_BINS)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics=self.metrics.collect())

  def source(self) -> Dict[str, torch.Tensor]:
    n = 128
    x = torch.randn(n, 4)
    label = (x.sum(dim=1) > 0).float()
    return {"x": x, "label": label}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.relu(self.fc1(data['x']))
    return self.fc2(x).squeeze(-1)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.binary_cross_entropy_with_logits(output, data['label'])

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None:
    self.metrics.update(output, data['label'], ctx)


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(
    model_params=None,
    metrics=MetricsBundle(scalars={}, histograms={}),
    round=0,
  )


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
  metrics += classification_metrics(metrics)
  return AggrState(
    params=weighted_fedavg([s.params for s in agent_states], weights),
    metrics=metrics,
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    metrics=aggr_state.metrics,
    round=inter_state.round + 1,
  )


def _finite(x: float) -> float:
  return x if math.isfinite(x) else 0.0


def export(state: ServerState, dir) -> None:
  pos = state.metrics.histograms.get(FINAL_STAGE + "roc_pos")
  neg = state.metrics.histograms.get(FINAL_STAGE + "roc_neg")
  if pos is None or neg is None:
    return
  total_pos = sum(pos) or 1.0
  total_neg = sum(neg) or 1.0
  tp = fp = 0.0
  points: List[Dict[str, float]] = [{"fpr": 0.0, "tpr": 0.0}]  # origin
  for k in range(len(pos) - 1, -1, -1):  # sweep threshold high->low
    tp += pos[k]
    fp += neg[k]
    points.append({"fpr": _finite(fp / total_neg), "tpr": _finite(tp / total_pos)})
  roc_auc = _finite(state.metrics.scalars.get(FINAL_STAGE + "roc_auc", 0.0))
  with open(os.path.join(str(dir), "roc.json"), "w") as f:
    json.dump({"roc_auc": roc_auc, "points": points}, f, indent=2, allow_nan=False)


if __name__ == "__main__":
  from ifed_player import play

  play(__file__, agents=2)
