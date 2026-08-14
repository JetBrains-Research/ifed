"""HF tokenizer baked into model.pt via a native custom class."""

import torch


class Tokenizer:
  @classmethod
  def from_file(cls, path: str, max_len: int):
    """Load an HF tokenizer.json into a native torch.classes.ifed.Tokenizer."""
    import ifed_agent_abi
    ifed_agent_abi.get_library()
    with open(path, "r", encoding="utf-8") as f:
      blob = f.read()
    return torch.classes.ifed.Tokenizer(blob, max_len)
