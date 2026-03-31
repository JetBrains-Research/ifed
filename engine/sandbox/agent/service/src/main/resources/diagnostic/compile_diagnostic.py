"""Compile pytorch-diag-plan.py into diagnostic zip artifacts.

Usage: python compile_diagnostic.py <plan.py> <compile_plan.py> <output_dir>

Produces:
  <output_dir>/pytorch-diag-plan.zip  — plan bundle (model.pt + config.json)
  <output_dir>/input-state.zip        — initial weights (tensors.safetensors)
"""

import json
import os
import sys
import tempfile
import zipfile

import torch
from safetensors.torch import save_file


def main():
  plan_py = sys.argv[1]
  compile_plan_py = sys.argv[2]
  output_dir = sys.argv[3]

  os.makedirs(output_dir, exist_ok=True)

  with tempfile.TemporaryDirectory() as tmp:
    model_pt = os.path.join(tmp, "model.pt")
    model_class_txt = os.path.join(tmp, "model_class.txt")
    weights_path = os.path.join(tmp, "input_weights.safetensors")
    config_path = os.path.join(tmp, "config.json")

    # Import and run compile_plan
    import importlib.util
    spec = importlib.util.spec_from_file_location("compile_plan", compile_plan_py)
    compiler = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(compiler)

    # Compile with --export-weights and --extract-config
    orig_argv = sys.argv
    sys.argv = [
      compile_plan_py, plan_py, model_pt, model_class_txt,
      "--export-weights", weights_path,
      "--extract-config", config_path,
    ]
    try:
      compiler.compile_plan(plan_py, model_pt, model_class_txt)
    finally:
      sys.argv = orig_argv

    # Create pytorch-diag-plan.zip (model.pt + config.json)
    plan_zip = os.path.join(output_dir, "pytorch-diag-plan.zip")
    with zipfile.ZipFile(plan_zip, "w", zipfile.ZIP_DEFLATED) as zf:
      zf.write(model_pt, "model.pt")
      zf.write(config_path, "config.json")

    # Create input-state.zip (tensors.safetensors)
    state_zip = os.path.join(output_dir, "input-state.zip")
    with zipfile.ZipFile(state_zip, "w", zipfile.ZIP_DEFLATED) as zf:
      zf.write(weights_path, "tensors.safetensors")

    print(f"Created: {plan_zip}", file=sys.stderr)
    print(f"Created: {state_zip}", file=sys.stderr)


if __name__ == "__main__":
  main()
