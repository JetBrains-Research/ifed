import json
import os
from typing import Dict

import torch
import torch.nn as nn

from data import TelemetryRaw, AgentState
from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params, TrainEvaluate, EvalStage

CAT_COLUMNS = [f.name for f in TelemetryRaw.schema if "categorical" in f.tags]


PLAN_DIR = os.path.dirname(os.path.abspath(__file__))


def _load_stats():
  with open(os.path.join(PLAN_DIR, "stats.json")) as f:
    stats = json.load(f)
  vocabs = {col: stats["vocabs"][col] for col in CAT_COLUMNS}
  median = {k: v["median"] for k, v in stats.get("scale", {}).items()}
  factor = {k: v["factor"] for k, v in stats.get("scale", {}).items()}
  return vocabs, median, factor


class TriggerModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.Adam(lr=0.001),
        evaluate=TrainEvaluate(
          stage=EvalStage.AFTER_TRAIN | EvalStage.BEFORE_TRAIN,
          dataset_frac=0.2
        )
      ),
      batch_size=64,
    )

    num_num_bool = sum(1 for f in TelemetryRaw.schema if f.dtype not in ("string", "categorical"))
    emb_dim = 8
    vocabs, median, factor = _load_stats()
    self.cat_columns = CAT_COLUMNS
    self.vocabs = vocabs
    self.median = median
    self.factor = factor
    self.cat_embs = nn.ModuleList([nn.Embedding(len(self.vocabs[col]) + 2, emb_dim) for col in CAT_COLUMNS])
    self.fc1 = nn.Linear(num_num_bool + len(CAT_COLUMNS) * emb_dim, 64)
    self.fc2 = nn.Linear(64, 1)

  def source(self, raw: TelemetryRaw) -> Dict[str, torch.Tensor]:
    valid = ~raw.target.is_null()
    num = torch.stack([
      raw.get_float(name).robust_scale(self.median[name], self.factor[name], 3.0).tensor()
      for name in raw.floats().names()
    ], dim=1)

    ints = raw.integers()
    iv = torch.where(ints.is_null(), torch.tensor(0.0), ints.tensors())

    bv = raw.booleans().to_signed().tensors().float()
    cat = torch.stack([raw.get_string(name).to_categorical(self.vocabs[name]).tensor() for name in self.cat_columns], dim=1)
    features = torch.cat([num, iv, bv], dim=1)
    target = raw.target.tensor().float()
    return {"features": features[valid], "cat": cat[valid], "target": target[valid]}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    cat = data["cat"].long()
    cat_parts = [emb(cat[:, j]) for j, emb in enumerate(self.cat_embs)]
    x_cat = torch.cat(cat_parts, dim=1)
    x = torch.cat([data["features"], x_cat], dim=1)
    return self.fc2(torch.relu(self.fc1(x))).squeeze(1)

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], stage: EvalStage) -> None:
    pass

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.binary_cross_entropy_with_logits(output, data["target"])

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self))
