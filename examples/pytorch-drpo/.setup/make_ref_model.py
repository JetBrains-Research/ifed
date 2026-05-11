"""Generate ref_model.pt for the DRPO example.

Run once before `ifed task run .` (or include the produced file in the
example directory). The values are seeded so re-running gives identical
weights — useful for reproducible eager and federated runs.

The file holds the bare state_dict of a single submodule (`weight`,
`bias`), loaded explicitly via `self.ref_model.load_state_dict(...)` in
plan.py.
"""
import torch
import torch.nn as nn
from pathlib import Path

# Seeded — reproducible across runs and machines.
torch.manual_seed(0xD9D)

dest = Path(__file__).parent.parent

ref = nn.Linear(4, 2)
out = dest / "ref_model.pt"
torch.save(ref.state_dict(), out)
print(f"wrote {out}")
