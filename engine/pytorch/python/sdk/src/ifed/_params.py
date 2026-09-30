"""Parameter transfer helpers and their TorchScript operator bindings."""

from typing import Dict, Optional
import torch


_TRANSFERRED_BY_AGENT = (
  "the agent transfers parameters itself; the compiler points this call at the "
  "bridge op, so it is not callable from plain Python"
)


def load_params(params: Optional[Dict[str, torch.Tensor]]) -> None:
  """Copy server-sent parameters into the model. Use inside ``load()``::

    def load(self, state: AgentState) -> None:
      load_params(state.params)

  ``None`` leaves the model's own initialized weights untouched (iteration-1 seeding).
  """
  raise NotImplementedError(f"load_params: {_TRANSFERRED_BY_AGENT}")


def dump_params() -> Dict[str, torch.Tensor]:
  """Return the trainable parameters to send back. Use inside ``dump()``::

    def dump(self) -> AgentState:
      return AgentState(params=dump_params())

  Frozen parameters are excluded. With FedSGD (``optimizer=None``) these are gradients.
  Unused trainable parameters contribute zero gradients.
  """
  raise NotImplementedError(f"dump_params: {_TRANSFERRED_BY_AGENT}")


def _register_param_ops() -> None:
  """Bind the two stubs to the bridge ops so TorchScript compiles them directly."""
  try:
    from torch.jit._builtins import _register_builtin
  except ImportError as e:
    raise ImportError(
      f"torch {torch.__version__} has no 'torch.jit._builtins._register_builtin'. It is a "
      f"private torch API that IFED depends on: without it load_params() and dump_params() "
      f"fail deep inside TorchScript compilation. Lower the torch pin in 'ifed-sdk' to a "
      f"version that still has it, or update the SDK to one that supports this torch."
    ) from e

  _register_builtin(load_params, "ifed::load_params")
  _register_builtin(dump_params, "ifed::dump_params")


_register_param_ops()
