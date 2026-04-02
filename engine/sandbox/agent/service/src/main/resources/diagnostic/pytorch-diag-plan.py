"""Minimal diagnostic plan for PyTorch engine smoke test."""

import torch
import torch.nn as nn
from dataclasses import dataclass
from ifed import field, FederateConfig, Optimizer


@dataclass
class DiagRecord:
  x: int = field()
  y: torch.Tensor = field()


class DiagModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 2)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, target.long())


def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[DiagRecord.y],
    target=DiagRecord.x,
    optimizer=Optimizer.Sgd(lr=0.01),
    local_epochs=1,
    batch_size=2,
  )
