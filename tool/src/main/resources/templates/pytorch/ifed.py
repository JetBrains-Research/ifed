"""
AUTO-GENERATED — do not edit.
"""

import os
import sys
import platform
import subprocess
import tempfile
from typing import Any

import torch
import torch.nn as nn
from torch.utils.data import TensorDataset
from safetensors.torch import save_file, load_file

_train_cli = None


def _find_train_cli() -> str:
  machine = platform.machine()
  if sys.platform == "darwin" and machine in ("arm64", "aarch64"):
    plat = "osx-aarch64"
  elif sys.platform == "linux" and machine in ("x86_64", "amd64"):
    plat = "linux-x86_64"
  elif sys.platform == "linux" and machine == "aarch64":
    plat = "linux-aarch64"
  else:
    raise RuntimeError(f"Unsupported platform: {sys.platform}-{machine}")

  cli_name = f"pytorch_train-{plat}"

  env_path = os.environ.get("IFED_BRIDGE_PATH")
  if env_path:
    candidate = os.path.join(env_path, cli_name)
    if os.path.isfile(candidate):
      return candidate
    raise RuntimeError(f"IFED_BRIDGE_PATH set but {cli_name} not found in: {env_path}")

  ifed_home = os.path.join(os.path.expanduser("~"), ".ifed", "pytorch", "native-libs")
  candidate = os.path.join(ifed_home, cli_name)
  if os.path.isfile(candidate):
    return candidate

  # Dev mode: walk up from cwd to find project build output
  d = os.path.abspath(os.getcwd())
  for _ in range(10):
    candidate = os.path.join(d, "engine", "pytorch", "agent", "build", "native-libs", cli_name)
    if os.path.isfile(candidate):
      return candidate
    parent = os.path.dirname(d)
    if parent == d:
      break
    d = parent

  raise RuntimeError(
    f"Training CLI {cli_name} not found. Searched:\n"
    f"  - $IFED_BRIDGE_PATH\n"
    f"  - {ifed_home}\n"
    f"  - <project>/engine/pytorch/agent/build/native-libs/\n"
    f"Set IFED_BRIDGE_PATH to the directory containing the binary."
  )


def _get_train_cli() -> str:
  global _train_cli
  if _train_cli is None:
    _train_cli = _find_train_cli()
  return _train_cli


_LOSS_MAP = {
  "CrossEntropyLoss": "CROSS_ENTROPY",
  "MSELoss": "MSE",
  "BCEWithLogitsLoss": "BCE_WITH_LOGITS",
}

_DTYPE_MAP = {
  torch.float32: "FLOAT32",
  torch.float64: "FLOAT64",
  torch.int32: "INT32",
  torch.int64: "INT64",
}


def _write_json_config(config, path, input_dims, target_dtype):
  import json

  opt = config["optimizer"]
  opt_type = opt["type"]
  optimizer = {"lr": opt.get("lr", 0.01)}

  if opt_type == "SGD":
    optimizer["type"] = "sgd"
    optimizer["params"] = {
      "momentum": opt.get("momentum", 0.0),
      "weight_decay": opt.get("weight_decay", 0.0),
    }
  elif opt_type == "Adam":
    optimizer["type"] = "adam"
    optimizer["params"] = {
      "beta1": opt.get("beta1", 0.9),
      "beta2": opt.get("beta2", 0.999),
      "weight_decay": opt.get("weight_decay", 0.0),
    }
  elif opt_type == "AdamW":
    optimizer["type"] = "adamw"
    optimizer["params"] = {
      "beta1": opt.get("beta1", 0.9),
      "beta2": opt.get("beta2", 0.999),
      "weight_decay": opt.get("weight_decay", 0.01),
    }
  else:
    raise ValueError(f"Unsupported optimizer: {opt_type}")

  loss_name = config["loss"]
  loss_key = _LOSS_MAP.get(loss_name)
  if loss_key is None:
    raise ValueError(f"Unsupported loss: {loss_name}. Supported: {list(_LOSS_MAP.keys())}")

  target_dtype_str = _DTYPE_MAP.get(target_dtype, "INT64")

  input_field = {"name": "input", "dtype": "FLOAT32"}
  if input_dims:
    input_field["dims"] = input_dims

  cfg = {
    "optimizer": optimizer,
    "loss": loss_key.lower(),
    "local_epochs": config["local_epochs"],
    "batch_size": config["batch_size"],
    "datasets": {
      "default": {
        "input": [input_field],
        "target": {"name": "target", "dtype": target_dtype_str},
      }
    },
  }

  with open(path, "w") as f:
    json.dump(cfg, f, indent=2)


def federate(model_class: type, agent_state: Any, dataset: TensorDataset, config: dict) -> Any:
  cli = _get_train_cli()
  with tempfile.TemporaryDirectory() as tmp:
    model_path = os.path.join(tmp, "model.pt")
    torch.jit.save(torch.jit.script(model_class()), model_path)

    input_path = os.path.join(tmp, "input.safetensors")
    save_file(agent_state, input_path)

    inputs, targets = dataset.tensors
    if inputs.dim() > 2:
      inputs = inputs.flatten(1)

    dataset_path = os.path.join(tmp, "dataset.safetensors")
    save_file({"input": inputs, "target": targets}, dataset_path)

    config_path = os.path.join(tmp, "config.json")
    input_dims = list(inputs.shape[1:])
    _write_json_config(config, config_path, input_dims, targets.dtype)

    output_path = os.path.join(tmp, "output.safetensors")
    result = subprocess.run(
      [cli, model_path, config_path, input_path, dataset_path, output_path],
      capture_output=True, text=True,
    )
    if result.returncode != 0:
      raise RuntimeError(f"Training failed: {result.stderr.strip()}")

    return load_file(output_path)
