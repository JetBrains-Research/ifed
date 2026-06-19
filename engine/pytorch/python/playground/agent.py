from typing import Dict

import torch
import torch.nn as nn

from data import SampleDataset, AgentState
from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params, TrainEvaluate, EvalStage, EvalContext


class TriggerModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(
        optimizer=Optimizer.Adam(lr=0.001),
        evaluate=TrainEvaluate(
          stage=EvalStage.AFTER_TRAIN | EvalStage.BEFORE_TRAIN,
          dataset_frac=0.5
        )
      ),
      batch_size=64,
    )

    self.fc1 = nn.Linear(2, 64)
    self.fc2 = nn.Linear(64, 1)

  def source(self, data: SampleDataset) -> Dict[str, torch.Tensor]:
    return {
      "features": torch.stack([data.ii.tensor().float(), data.ff.tensor()], dim=1),
      "target": data.bb.tensor().float().unsqueeze(1),
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(data["features"])))

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None:
    pass

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.binary_cross_entropy_with_logits(output, data["target"])

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self))
