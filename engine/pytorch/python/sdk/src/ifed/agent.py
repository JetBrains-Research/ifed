"""IFED agent-side federated training runtime for PyTorch.

ctypes bridge to the C++ libtorch training loop. The native library is
resolved from IFED_BRIDGE_PATH or ~/.ifed/pytorch/native-libs/.
"""

import os
import sys
from contextlib import contextmanager
from threading import Lock

from ifed_agent_abi import get_library
from ._failures import AgentExecutionError, decode_context

_STDOUT_LOCK = Lock()


@contextmanager
def _suppress_stdout():
  with _STDOUT_LOCK, open(os.devnull, "wb") as quiet:
    for stream in (sys.stdout, sys.__stdout__):
      if stream is not None:
        stream.flush()
    with os.fdopen(os.dup(1), "wb") as original:
      try:
        os.dup2(quiet.fileno(), 1)
        yield
      finally:
        os.dup2(original.fileno(), 1)


def _b(s: str) -> bytes:
  return s.encode("utf-8")


def train(model_path: str, config_path: str, input_state_path: str,
          dataset_dir: str, output_state_path: str,
          device: str = "cpu", cache_dir: str = ""):
  lib = get_library()
  with _suppress_stdout():
    rc = lib.pytorch_train(
      _b(model_path), _b(config_path), _b(input_state_path),
      _b(dataset_dir), _b(output_state_path), _b(device), _b(cache_dir),
    )
  if rc != 0:
    raise AgentExecutionError(lib.get_last_training_reason().decode("utf-8", errors="replace"),
                              lib.get_last_training_stage().decode("utf-8", errors="replace"),
                              context=decode_context(lib.get_last_training_context().decode("utf-8", errors="replace")))


def detect_device() -> str:
  return get_library().pytorch_gpu_device().decode("utf-8")


def device_name() -> str:
  return get_library().pytorch_gpu_device_name().decode("utf-8")
