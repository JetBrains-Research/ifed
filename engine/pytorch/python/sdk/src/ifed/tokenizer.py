"""HF tokenizer baked into model.pt via a native custom class."""

import torch

_QUALIFIED = "torch.classes.ifed.Tokenizer"


def _native():
  """The native class itself, which is what a TorchScript annotation has to resolve to."""
  import ifed_agent_abi
  ifed_agent_abi.get_library()
  return torch.classes.ifed.Tokenizer


def _is_tokenizer(obj) -> bool:
  """True for what ``from_file`` returns, as opposed to any other native object."""
  if not isinstance(obj, torch.ScriptObject):
    return False
  return obj._type().qualified_name().endswith(_QUALIFIED)


class Tokenizer:
  @classmethod
  def from_file(cls, path: str, max_len: int):
    """Load an HF tokenizer.json into a native torch.classes.ifed.Tokenizer."""
    with open(path, "r", encoding="utf-8") as f:
      blob = f.read()
    return _native()(blob, max_len)
