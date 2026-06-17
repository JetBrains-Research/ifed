import json
import torch
import torch.nn as nn
from typing import Dict, List, NamedTuple, Optional
from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params, TrainEvaluate, EvalStage, EvalContext, BinaryMetrics
from trigger_data import TelemetryRaw


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: Dict[str, float]


class TriggerModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.AdamW(lr=5e-5, weight_decay=0.001),
        evaluate=TrainEvaluate(
          stage=EvalStage.AFTER_TRAIN | EvalStage.BEFORE_TRAIN,
          dataset_frac=0.2
        ),
        local_epochs=2,
      ),
      batch_size=64,
    )

    num_num_bool = sum(1 for f in TelemetryRaw.schema if f.dtype not in ("string", "categorical"))
    cat_emb_dim = 32
    hidden_dims = [256, 128]
    out_dim = 64
    embed_dropout = 0.05
    mlp_dropout = 0.1
    self.pos_weight = 9.22

    with open("stats.json") as f:
      stats = json.load(f)

    self.cat_columns = [f.name for f in TelemetryRaw.schema if "categorical" in f.tags]
    self.vocabs = {col: stats["vocabs"][col] for col in self.cat_columns}
    self.median = {k: v["median"] for k, v in stats.get("scale", {}).items()}
    self.factor = {k: v["factor"] for k, v in stats.get("scale", {}).items()}
    self.cat_embs = nn.ModuleList([nn.Embedding(len(self.vocabs[col]) + 2, cat_emb_dim) for col in self.cat_columns])
    self.embed_dropout = nn.Dropout(embed_dropout)

    in_dim = num_num_bool + len(self.cat_columns) * cat_emb_dim
    layers: List[nn.Module] = []
    prev = in_dim
    for h in hidden_dims:
      layers.extend([nn.Linear(prev, h), nn.ReLU(), nn.Dropout(mlp_dropout)])
      prev = h
    layers.append(nn.Linear(prev, out_dim))
    self.mlp = nn.Sequential(*layers)
    self.head = nn.Linear(out_dim, 1)
    self.metrics = BinaryMetrics()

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
    x = torch.cat([data["features"], self.embed_dropout(x_cat)], dim=1)
    return self.head(self.mlp(x)).squeeze(1)

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], stage: EvalStage, epoch: int = -1) -> None:
    ctx = EvalContext(stage, epoch)
    self.metrics.update(output, data["target"], ctx)
    loss = torch.nn.functional.binary_cross_entropy_with_logits(output, data["target"])
    self.metrics.track_avg("loss", loss.item(), ctx)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    pw = torch.tensor([self.pos_weight], device=output.device)
    loss_val = torch.nn.functional.binary_cross_entropy_with_logits(output, data["target"], pos_weight=pw)
    self.metrics.track_avg("train_loss", loss_val.item(), EvalContext(EvalStage.NONE))
    return loss_val

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics=self.metrics.collect())
