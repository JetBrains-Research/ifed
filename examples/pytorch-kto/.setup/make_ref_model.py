"""Generate per-submodule ref_*.pt files for the KTO example.

Run once before `ifed task run .` (or include the produced files in the
example directory). The values are seeded so re-running gives identical
weights — useful for reproducible eager and federated runs.

Each file holds the bare state_dict of a single submodule (`weight`,
`bias`), loaded explicitly in plan.py via `self.ref_fc1.load_state_dict(...)`
and `self.ref_fc2.load_state_dict(...)`.
"""
import torch
import torch.nn as nn
from pathlib import Path

# Seeded — reproducible across runs and machines.
torch.manual_seed(0xC0DE)

dest = Path(__file__).parent.parent
for name, layer in [
  ("ref_fc1", nn.Linear(16, 16)),
  ("ref_fc2", nn.Linear(16, 1)),
]:
  out = dest / f"{name}.pt"
  torch.save(layer.state_dict(), out)
  print(f"wrote {out}")
