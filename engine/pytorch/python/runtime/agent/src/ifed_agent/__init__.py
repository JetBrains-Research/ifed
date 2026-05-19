"""IFED agent-side federated training runtime for PyTorch.

Python bindings over the C++ libtorch training loop from
engine/pytorch/agent/src/main/cpp/. Built via pybind11 + scikit-build-core.
"""

import torch  # noqa: F401 — loads libtorch before our native extension
from ifed_agent._native import train, run_builder, detect_device, device_name

__all__ = ["train", "run_builder", "detect_device", "device_name"]
