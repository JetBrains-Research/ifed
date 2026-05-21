"""IFED agent-side federated training runtime for PyTorch.

ctypes bridge to the C++ libtorch training loop. The native library is
resolved from IFED_BRIDGE_PATH or ~/.ifed/pytorch/native-libs/.
"""

import ctypes
import os
import sys
from pathlib import Path


def _find_repo_root() -> Path | None:
  p = Path(__file__).resolve().parent
  while p != p.parent:
    if (p / "settings.gradle.kts").exists():
      return p
    p = p.parent
  return None


def _find_native_lib() -> str:
  ext = "dylib" if sys.platform == "darwin" else "so"
  pattern = f"libpytorch_agent_bridge_play*.{ext}"
  search_dirs: list[Path] = []
  bridge_path = os.environ.get("IFED_BRIDGE_PATH")
  if bridge_path:
    search_dirs.append(Path(bridge_path))
  root = _find_repo_root()
  if root:
    search_dirs.append(root / "engine" / "pytorch" / "agent" / "build" / "native-libs")
  search_dirs.append(Path.home() / ".ifed" / "pytorch" / "native-libs")
  for d in search_dirs:
    candidates = list(d.glob(pattern))
    if candidates:
      return str(candidates[0])
  raise FileNotFoundError(
    f"libpytorch_agent_bridge_play not found in {[str(d) for d in search_dirs]}. "
    f"Build with ./gradlew :engine:pytorch:agent:copyLibtorchDeps or set IFED_BRIDGE_PATH."
  )


_lib = None


def _get_lib():
  global _lib
  if _lib is not None:
    return _lib
  import torch  # noqa: F401 — loads libtorch before our native lib
  lib = ctypes.CDLL(_find_native_lib())
  lib.pytorch_train.argtypes = [ctypes.c_char_p] * 7
  lib.pytorch_train.restype = ctypes.c_int
  lib.pytorch_run_builder_record_by_record.argtypes = [
    ctypes.c_char_p, ctypes.c_char_p, ctypes.c_char_p, ctypes.c_long, ctypes.c_char_p,
  ]
  lib.pytorch_run_builder_record_by_record.restype = ctypes.c_int
  lib.get_last_training_error.argtypes = []
  lib.get_last_training_error.restype = ctypes.c_char_p
  lib.pytorch_gpu_device.argtypes = []
  lib.pytorch_gpu_device.restype = ctypes.c_char_p
  lib.pytorch_gpu_device_name.argtypes = []
  lib.pytorch_gpu_device_name.restype = ctypes.c_char_p
  _lib = lib
  return lib


def _b(s: str) -> bytes:
  return s.encode("utf-8")


def train(model_path: str, config_path: str, input_state_path: str,
          dataset_dir: str, output_state_path: str,
          device: str = "cpu", cache_dir: str = ""):
  lib = _get_lib()
  rc = lib.pytorch_train(
    _b(model_path), _b(config_path), _b(input_state_path),
    _b(dataset_dir), _b(output_state_path), _b(device), _b(cache_dir),
  )
  if rc != 0:
    raise RuntimeError(lib.get_last_training_error().decode("utf-8"))


def run_builder(builder_path: str, base_dataset_path: str = "",
                output_path: str = "", generator_limit: int = 10000,
                device: str = "cpu"):
  lib = _get_lib()
  rc = lib.pytorch_run_builder_record_by_record(
    _b(builder_path), _b(base_dataset_path), _b(output_path),
    generator_limit, _b(device),
  )
  if rc != 0:
    raise RuntimeError(lib.get_last_training_error().decode("utf-8"))


def detect_device() -> str:
  return _get_lib().pytorch_gpu_device().decode("utf-8")


def device_name() -> str:
  return _get_lib().pytorch_gpu_device_name().decode("utf-8")
