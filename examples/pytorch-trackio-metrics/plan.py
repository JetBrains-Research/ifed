"""
Trackio Live Metrics — Federated PyTorch Plan
=============================================
A full metric-collection demo on a real dataset (Iris, fetched by each agent from a public URL).
The task is binary — virginica (species 2) vs the rest — which is NOT trivially separable
(versicolor and virginica overlap), so the model learns gradually and the charts actually move.

It uses the SDK's `BinaryMetrics(auc_bins=...)` to build a federated ROC at three eval stages
(BEFORE_TRAIN, AFTER_EPOCH per local epoch, AFTER_TRAIN). `aggregate()` pools everything with the
built-in helpers — `aggregate_metrics()` (sum/avg the agents' scalars, sum the ROC histograms,
derive FedAvg weights), `weighted_fedavg()` (parameter averaging), and `classification_metrics()`
(derive AUC / precision / recall / F1 per stage) — and streams the pooled metrics live to Trackio
via `ifed.server.push_metrics()`. With `metrics: { backend: trackio }` in task.yaml, `ifed task run`
prints the dashboard URL.
"""

import torch
import torch.nn as nn
from pathlib import Path
from typing import Dict, NamedTuple, Optional

from ifed import (
  Dataset, Float, Integer, FederatedModel, Flow, Optimizer, TrainEvaluate, EvalStage, EvalContext,
  BinaryMetrics, MetricsBundle, aggregate_metrics, classification_metrics,
  weighted_fedavg, load_params, dump_params,
)

AUC_BINS = 16


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class IrisVirginica(FederatedModel):
  """Virginica (species 2) vs the rest — a single logit, so BinaryMetrics can build a ROC."""

  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.Sgd(lr=0.05),
        local_epochs=2,
        # Evaluate at all three stages so the dashboard shows before_train / after_epoch_* / after_train.
        evaluate=TrainEvaluate(
          stage=EvalStage.BEFORE_TRAIN | EvalStage.AFTER_EPOCH | EvalStage.AFTER_TRAIN,
          dataset_frac=0.3,
        ),
      ),
      batch_size=8,
    )
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 1)
    self.metrics = BinaryMetrics(auc_bins=AUC_BINS)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics=self.metrics.collect())

  def source(self, data: Iris) -> Dict[str, torch.Tensor]:
    d = data.tensors()
    label = (d["species"] == 2).float()  # virginica vs the rest
    # Iris is species-sorted, and the eval split is the contiguous tail — shuffle so both the
    # train and eval slices are class-balanced; standardize so the model converges visibly.
    perm = torch.randperm(label.shape[0])
    out: Dict[str, torch.Tensor] = {}
    for name in ("sepal_length", "sepal_width", "petal_length", "petal_width"):
      col = d[name]
      col = (col - col.mean()) / (col.std() + 1e-6)
      out[name] = col[perm]
    out["label"] = label[perm]
    return out

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.cat([
      data['sepal_length'].unsqueeze(1),
      data['sepal_width'].unsqueeze(1),
      data['petal_length'].unsqueeze(1),
      data['petal_width'].unsqueeze(1),
    ], dim=1)
    return self.fc2(torch.relu(self.fc1(x))).squeeze(-1)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.binary_cross_entropy_with_logits(output, data['label'])

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None:
    self.metrics.update(output, data['label'], ctx)


def _weight_norm(params: Optional[Dict[str, torch.Tensor]]) -> Optional[float]:
  if not params:
    return None
  total = torch.zeros(())
  for p in params.values():
    total = total + (p.float() ** 2).sum()
  return torch.sqrt(total).item()


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)


def prepare(server_state: ServerState):
  import ifed.server

  # push_metrics also works from prepare()/finalize(); here prepare reports the global-model norm
  # shipped to the agents this round (absent on round 1, where model.pt holds the initial weights).
  norm = _weight_norm(server_state.model_params)
  if norm is not None:
    ifed.server.push_metrics(MetricsBundle(scalars={"incoming_weight_norm": norm}, histograms={}))
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  import ifed.server

  # Pool the agents' metrics (scalars reduced by suffix; ROC histograms summed element-wise)
  # and derive FedAvg weights from the per-agent sample counts.
  metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
  # Derive AUC / precision / recall / F1 per stage from the pooled confusion matrix + ROC histograms.
  metrics += classification_metrics(metrics)
  # Stream this round's metrics (scalars + ROC histograms, at every stage) live to Trackio.
  ifed.server.push_metrics(metrics)
  return AggrState(params=weighted_fedavg([s.params for s in agent_states], weights))


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  import ifed.server

  norm = _weight_norm(aggr_state.params)
  if norm is not None:
    ifed.server.push_metrics(MetricsBundle(scalars={"aggregated_weight_norm": norm}, histograms={}))
  return ServerState(model_params=aggr_state.params, round=inter_state.round + 1)


if __name__ == "__main__":
  from ifed_player import play

  # Local `make play` uses synthetic records; the federated run fetches the real Iris parquet
  # (see simulation.yaml).
  dataset = [
    {
      "sepal_length": torch.randn(1).squeeze(), "sepal_width": torch.randn(1).squeeze(),
      "petal_length": torch.randn(1).squeeze(), "petal_width": torch.randn(1).squeeze(),
      "species": torch.randint(0, 3, (1,)).squeeze(),
    }
    for _ in range(32)
  ]

  play(__file__, datasets=[{"Iris": dataset}])
