"""
Dataset records for the multi-file plan.

Imported by both `model.py` (for the `forward` / `loss` / `preprocess` type
annotations) and `plan.py` (for the `test()` smoke check).
"""

from ifed import Dataset, Float, Int


class Synthetic(Dataset):
  x = Float[4]
  label = Int
