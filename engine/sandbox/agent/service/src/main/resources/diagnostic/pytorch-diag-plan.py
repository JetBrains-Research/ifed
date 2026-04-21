"""Minimal diagnostic plan for PyTorch engine smoke test."""

import torch
import torch.nn as nn

from ifed import Dataset, field, FederateConfig, Optimizer


class Diag(Dataset):
  x = field(int)
  y = field(float)


class DiagModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.w = nn.Parameter(torch.ones(1))
    self.b = nn.Parameter(torch.zeros(1))

  def forward(self, data: Diag) -> torch.Tensor:
    return data.x.float() * self.w + self.b

  def loss(self, output: torch.Tensor, data: Diag) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output, data.y)

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01),
      local_epochs=1,
      batch_size=2,
    )
