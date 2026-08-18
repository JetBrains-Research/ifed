"""HF tokenizer baked into model.pt via a native custom class."""

import os

import torch


ASSETS_DIR_ENV = "IFED_ASSETS_DIR"


def _asset_path(path: str) -> str:
  """Resolve a relative asset against IFED_ASSETS_DIR.

  A plan is compiled wherever it happens to live, so neither the process cwd nor the
  calling frame is a stable anchor; the directory is stated explicitly or not at all.
  """
  if os.path.isabs(path):
    return path
  root = os.environ.get(ASSETS_DIR_ENV)
  if not root:
    raise RuntimeError(
      f"cannot resolve the relative asset '{path}': set {ASSETS_DIR_ENV} to the directory "
      f"holding the plan's assets, or pass an absolute path"
    )
  return os.path.join(root, path)


class Tokenizer:
  @classmethod
  def from_file(cls, path: str, max_len: int):
    """Load an HF tokenizer.json into a native torch.classes.ifed.Tokenizer."""
    import ifed_agent_abi
    ifed_agent_abi.get_library()
    with open(_asset_path(path), "r", encoding="utf-8") as f:
      blob = f.read()
    return torch.classes.ifed.Tokenizer(blob, max_len)
