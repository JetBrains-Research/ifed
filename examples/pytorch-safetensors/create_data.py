"""
Helper script to create the train.safetensors file for this example.

Run: python create_data.py
"""

from safetensors.torch import save_file
import torch

n = 20
x0 = torch.randn(n)
x1 = torch.randn(n)
label = ((x0 + x1) > 0).long()

save_file({"x0": x0, "x1": x1, "label": label}, "train.safetensors")
print(f"Created train.safetensors with {n} records")
