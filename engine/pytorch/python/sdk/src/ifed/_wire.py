"""On-disk state format, shared by the compiler, the server and the C++ bridge.

State formats:

- ``IFED`` + native torch pickle — incoming agent contributions, with an 8-byte header.
- ``CPKL`` + pickle — server, inter and aggregate states, with an 8-byte header. NamedTuple
  identity is stripped on write and rebuilt from the callback's annotation on read,
  so no class reference reaches the wire.
- ``PK\\x03\\x04`` — scripted state codecs sent to agents, and legacy plan-owned archives.
"""

import collections
import io
import os
import pickle

import torch

from ifed._torchscript import load as jit_load, save as jit_save

IFED_MAGIC = b"IFED"
CPKL_MAGIC = b"CPKL"
ZIP_MAGIC = b"PK\x03\x04"
HEADER_SIZE = 8
CODEC_NAME = "state_codec.pt"
_TORCH_DTYPES = {name: value for name, value in vars(torch).items() if isinstance(value, torch.dtype)}


def _load_tensor_storage(payload):
  return torch.load(io.BytesIO(payload), map_location="cpu", weights_only=True)


class _StateUnpickler(pickle._Unpickler):
  def find_class(self, module, name):
    if (module, name) == ("collections", "OrderedDict"):
      return collections.OrderedDict
    if (module, name) == ("torch.storage", "_load_from_bytes"):
      return _load_tensor_storage
    if module == "torch._utils" and name in (
      "_rebuild_tensor", "_rebuild_tensor_v2", "_rebuild_tensor_v3",
    ):
      return getattr(torch._utils, name)
    if module == "torch" and name in _TORCH_DTYPES:
      return _TORCH_DTYPES[name]
    raise pickle.UnpicklingError(f"Forbidden state pickle global: {module}.{name}")

  def get_extension(self, code):
    # Cached pickle extensions bypass find_class's allowlist.
    raise pickle.UnpicklingError("State pickle extensions are forbidden")


def load_python_state(payload):
  return _StateUnpickler(io.BytesIO(payload)).load()


def write_blob(path, magic: bytes, payload: bytes) -> None:
  parent = os.path.dirname(os.path.abspath(path))
  if parent:
    os.makedirs(parent, exist_ok=True)
  tmp = path + ".tmp"
  for candidate in (path, tmp):
    if os.path.islink(candidate):
      raise ValueError(f"refusing to write through a symlink at {candidate}")
  with open(tmp, "wb") as f:
    f.write(magic.ljust(HEADER_SIZE, b"\x00"))
    f.write(payload)
  os.replace(tmp, path)


def as_plain_tuples(value):
  if isinstance(value, torch.Tensor):
    return value.detach().cpu()
  if isinstance(value, tuple):  # NamedTuple identity is dropped on purpose
    return tuple(as_plain_tuples(v) for v in value)
  if isinstance(value, list):
    return [as_plain_tuples(v) for v in value]
  if isinstance(value, dict):
    return {k: as_plain_tuples(v) for k, v in value.items()}
  return value


def _load_codec(codec_path):
  # deliberately uncached: this module travels by value, and a module-level cache
  # holding a scripted codec would be pickled along with it
  return jit_load(codec_path, map_location="cpu")


def save_agent_state(state, path, codec_path) -> None:
  """Written through the compiled codec, so the state type comes from its schema.

  That is what lets empty dicts and lists survive: torch cannot infer their
  element type from Python, but the scripted signature already declares it.
  """
  if not os.path.exists(codec_path):
    raise ValueError(
      f"No state codec at '{codec_path}'. The compiler emits it next to the "
      f"server plan; recompile the plan to produce it."
    )
  codec = _load_codec(codec_path)
  # the codec's NamedTuple type belongs to its own compilation unit, so hand it
  # plain tuples and let put_state's schema name the fields
  codec.put_state(as_plain_tuples(state))
  tmp = path + ".tmp"
  if os.path.islink(path) or os.path.islink(tmp):
    raise ValueError(f"refusing to write through a symlink at {path}")
  parent = os.path.dirname(os.path.abspath(path))
  if parent:
    os.makedirs(parent, exist_ok=True)
  jit_save(codec, tmp)
  os.replace(tmp, path)


def save_python_state(state, path) -> None:
  """Data only: NamedTuple identity is dropped, so no class reference reaches the wire.

  The reader rebuilds the declared types from the callback's annotation, which travels
  in the bundle, so this needs no pickler that can embed code.
  """
  write_blob(path, CPKL_MAGIC, pickle.dumps(as_plain_tuples(state), protocol=4))


def payload_of(path, magic: bytes) -> bytes:
  """Header is the 4-byte magic plus a 4-byte LE version the readers ignore, so
  only the magic is compared — the bridge writes version 1 there, not padding."""
  with open(path, "rb") as f:
    buf = f.read()
  if len(buf) < HEADER_SIZE:
    raise ValueError(
      f"State file at '{path}' is shorter than the {HEADER_SIZE}-byte header."
    )
  if buf[:len(magic)] != magic:
    raise ValueError(
      f"State file at '{path}' does not start with {magic.decode()} magic; "
      f"got {buf[:len(magic)]!r}."
    )
  return buf[HEADER_SIZE:]
