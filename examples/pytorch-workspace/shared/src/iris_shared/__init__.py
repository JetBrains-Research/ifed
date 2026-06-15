"""Schema and helpers shared by every task in the workspace.

Both `task-a` and `task-b` import `Iris` and `fedavg` from here, so the dataset
definition and the aggregation rule live in exactly one place.
"""

from typing import Dict, List

import torch

from ifed import Dataset, Float, Integer


class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


def fedavg(param_sets: List[Dict[str, torch.Tensor]]) -> Dict[str, torch.Tensor]:
  keys = param_sets[0].keys()
  return {k: torch.stack([p[k] for p in param_sets]).mean(dim=0) for k in keys}
