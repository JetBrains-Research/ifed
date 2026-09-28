"""IFED native libs for PyTorch."""

import ctypes
import os
import sys
from pathlib import Path


def _find_native_lib() -> str:
  ext = "dylib" if sys.platform == "darwin" else "so"
  pattern = f"libpytorch_agent_bridge_play*.{ext}"
  bridge_path = Path(os.environ.get("IFED_BRIDGE_PATH", Path(os.path.dirname(__file__)) / "_native"))
  candidates = list(bridge_path.glob(pattern))
  if not candidates:
    raise FileNotFoundError(
      f"libpytorch_agent_bridge_play not found in {bridge_path}. Set IFED_BRIDGE_PATH."
    )

  return str(candidates[0])


_lib = None


def get_library():
  global _lib
  if _lib is not None:
    return _lib
  import torch  # noqa: F401 — loads libtorch before our native lib
  lib = ctypes.CDLL(_find_native_lib())
  lib.pytorch_train.argtypes = [ctypes.c_char_p] * 7
  lib.pytorch_train.restype = ctypes.c_int
  lib.get_last_training_error.argtypes = []
  lib.get_last_training_error.restype = ctypes.c_char_p
  lib.get_last_training_reason.argtypes = []
  lib.get_last_training_reason.restype = ctypes.c_char_p
  lib.get_last_training_stage.argtypes = []
  lib.get_last_training_stage.restype = ctypes.c_char_p
  lib.get_last_training_context.argtypes = []
  lib.get_last_training_context.restype = ctypes.c_char_p
  lib.pytorch_gpu_device.argtypes = []
  lib.pytorch_gpu_device.restype = ctypes.c_char_p
  lib.pytorch_gpu_device_name.argtypes = []
  lib.pytorch_gpu_device_name.restype = ctypes.c_char_p
  _lib = lib
  return lib
