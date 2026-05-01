"""
Model for the multi-file plan.

Defines the `nn.Module` (forward / loss) and the `federate()` config.
References `Synthetic` from `datasets.py` via a regular Python import —
this works because the IFED PyTorch loader puts the plan directory on
`sys.path` at both compile time and runtime.
"""

import torch
import torch.nn as nn

from ifed import FederateConfig, Optimizer

from datasets import Synthetic


class BinaryClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 2)

  def forward(self, data: Synthetic) -> torch.Tensor:
    x = torch.relu(self.fc1(data.x))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Synthetic) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data.label.long())

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Sgd(lr=0.01),
      local_epochs=1,
      batch_size=16,
    )
