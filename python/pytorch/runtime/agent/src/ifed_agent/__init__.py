"""IFED agent-side federated training runtime for PyTorch.

This package provides Python bindings over the C++ libtorch training loop.
The C++ sources live in engine/pytorch/agent/src/main/cpp/ and are compiled
via pybind11 (scikit-build-core) into a platform-specific extension module.

Currently a skeleton — C++ bindings will be added in a follow-up.
"""


def run_training(model_pt: str, config_json: str, datasets_dir: str,
                 agent_state_path: str, output_path: str,
                 device: str = "cpu") -> None:
  """Run the C++ training loop on a compiled TorchScript model."""
  raise NotImplementedError(
    "ifed-pytorch-agent-runtime C++ bindings not yet available. "
    "Install with: pip install ifed-pytorch-agent-runtime[native]"
  )


def detect_device() -> str:
  """Detect best available device: 'cuda', 'mps', or 'cpu'."""
  raise NotImplementedError(
    "ifed-pytorch-agent-runtime C++ bindings not yet available."
  )


def run_builder(builder_pt: str, source_path: str | None,
                output_path: str) -> None:
  """Run a compiled TorchScript builder to produce a virtual dataset."""
  raise NotImplementedError(
    "ifed-pytorch-agent-runtime C++ bindings not yet available."
  )
