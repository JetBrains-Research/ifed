"""IFED agent-side federated training runtime for PyTorch.

ctypes bridge to the C++ libtorch training loop. The native library is
resolved from IFED_BRIDGE_PATH or the installed agent ABI wheel's native payload.
Source/editable installs require IFED_BRIDGE_PATH.
"""

import json

from ifed_agent_abi import get_library
from ._failures import AgentExecutionError, decode_context


def _b(s: str) -> bytes:
  return s.encode("utf-8")


def train(model_path: str, config_path: str, input_state_path: str,
          dataset_dir: str, output_state_path: str,
          device: str = "cpu", *, allow_cpu_fallback: bool = False):
  lib = get_library()
  rc = lib.pytorch_train(
    _b(model_path), _b(config_path), _b(input_state_path),
    _b(dataset_dir), _b(output_state_path), _b(device), 0, int(allow_cpu_fallback),
  )
  if rc != 0:
    raise AgentExecutionError(lib.get_last_training_reason().decode("utf-8", errors="replace"),
                              lib.get_last_training_stage().decode("utf-8", errors="replace"),
                              context=decode_context(lib.get_last_training_context().decode("utf-8", errors="replace")))

  return json.loads(lib.get_last_training_warnings().decode("utf-8"))


def detect_device() -> str:
  return get_library().pytorch_gpu_device().decode("utf-8")


def device_name() -> str:
  return get_library().pytorch_gpu_device_name().decode("utf-8")
