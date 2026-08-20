"""IFED agent-side federated training runtime for PyTorch.

ctypes bridge to the C++ libtorch training loop. The native library is
resolved from IFED_BRIDGE_PATH or ~/.ifed/pytorch/native-libs/.
"""

from ifed_agent_abi import get_library


def _b(s: str) -> bytes:
  return s.encode("utf-8")


def train(model_path: str, config_path: str, input_state_path: str,
          dataset_dir: str, output_state_path: str,
          device: str = "cpu", cache_dir: str = ""):
  lib = get_library()
  rc = lib.pytorch_train(
    _b(model_path), _b(config_path), _b(input_state_path),
    _b(dataset_dir), _b(output_state_path), _b(device), _b(cache_dir),
  )
  if rc != 0:
    raise RuntimeError(lib.get_last_training_error().decode("utf-8"))


def detect_device() -> str:
  return get_library().pytorch_gpu_device().decode("utf-8")


def device_name() -> str:
  return get_library().pytorch_gpu_device_name().decode("utf-8")
