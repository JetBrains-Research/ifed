"""
Helper script to create the iris.safetensors file for this example.

Underscore-prefixed so the plan loader keeps it off the server (one-time local helper).
Run: python _create_data.py
"""

from safetensors.torch import save_file
import torch

n = 30
sepal_length = torch.randn(n) * 0.8 + 5.8
sepal_width = torch.randn(n) * 0.4 + 3.0
petal_length = torch.randn(n) * 1.8 + 3.8
petal_width = torch.randn(n) * 0.8 + 1.2
species = torch.randint(0, 3, (n,)).long()

save_file({
  "sepal_length": sepal_length,
  "sepal_width": sepal_width,
  "petal_length": petal_length,
  "petal_width": petal_width,
  "species": species,
}, "iris.safetensors")
print(f"Created iris.safetensors with {n} records")
