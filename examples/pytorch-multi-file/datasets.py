"""
Dataset records for the multi-file plan.

Imported by both `model.py` (for the `forward` / `loss` / `preprocess` type
annotations) and `plan.py` (for the `test()` smoke check).
"""

import torch
from typing import Optional

from ifed import Dataset, field, state


class Synthetic(Dataset):
  x = field(float, size=4)
  label = field(int)

  # Generator state — emit a fixed number of records per agent.
  counter = state(int)

  def make(self) -> "Optional[Synthetic.Record]":
    if self.counter >= 50:
      return None
    self.counter += 1
    x = torch.randn(4)
    label = torch.tensor(1 if x.sum().item() > 0 else 0)
    return Synthetic.Record(x=x, label=label)
