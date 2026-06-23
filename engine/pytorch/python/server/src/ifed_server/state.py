"""NamedTuple inspection helpers and _StateWrapper synthesis for server state serialization."""
import importlib.util
import inspect
import os
import re
import sys
import tempfile
import textwrap
from typing import get_type_hints


_PY_IDENTIFIER_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")


def _is_user_named_tuple(cls, plan_dir=None) -> bool:
  if not isinstance(cls, type):
    return False
  if cls is tuple:
    return False
  if not (issubclass(cls, tuple) and hasattr(cls, "_fields")):
    return False
  module = getattr(cls, "__module__", None)
  if module == "__main__":
    return True
  if plan_dir is None:
    return False
  try:
    source_file = inspect.getsourcefile(cls)
  except (OSError, TypeError):
    source_file = None
  if not source_file:
    return False
  try:
    is_plan_side = (
      os.path.commonpath([plan_dir, os.path.realpath(source_file)]) == plan_dir
    )
  except ValueError:
    is_plan_side = False
  if not is_plan_side:
    return False
  qualname = getattr(cls, "__qualname__", "") or ""
  if qualname.endswith(".Record"):
    return False
  return True


def _named_tuple_field_classes(cls, plan_dir=None) -> list:
  try:
    hints = get_type_hints(cls)
  except Exception:
    return []
  out = []
  for hint in hints.values():
    if isinstance(hint, type) and _is_user_named_tuple(hint, plan_dir):
      out.append(hint)
      continue
    args = getattr(hint, "__args__", None)
    if args:
      for arg in args:
        if isinstance(arg, type) and _is_user_named_tuple(arg, plan_dir):
          out.append(arg)
  return out


def _collect_user_named_tuples(plan_module, plan_dir=None) -> list:
  """User NamedTuples in topological order (deps first)."""
  collected: list = []
  seen: set = set()
  for name in dir(plan_module):
    obj = getattr(plan_module, name, None)
    if not _is_user_named_tuple(obj, plan_dir):
      continue
    if id(obj) in seen:
      continue
    seen.add(id(obj))
    collected.append(obj)

  if not collected:
    return []

  collected_ids = {id(c) for c in collected}
  deps: dict = {id(c): [] for c in collected}
  for c in collected:
    for d in _named_tuple_field_classes(c, plan_dir):
      if id(d) in collected_ids and id(d) != id(c):
        deps[id(c)].append(id(d))

  ordered: list = []
  visited: set = set()
  in_progress: set = set()

  def _visit(cls):
    cid = id(cls)
    if cid in visited:
      return
    if cid in in_progress:
      return
    in_progress.add(cid)
    for did in deps.get(cid, []):
      for d in collected:
        if id(d) == did:
          _visit(d)
          break
    in_progress.discard(cid)
    visited.add(cid)
    ordered.append(cls)

  for c in collected:
    _visit(c)

  return ordered


def _collect_user_named_tuple_sources(plan_module, plan_dir=None) -> list:
  ordered = _collect_user_named_tuples(plan_module, plan_dir)
  sources = []
  for c in ordered:
    try:
      src = textwrap.dedent(inspect.getsource(c))
    except (OSError, TypeError):
      continue
    sources.append(src)
  return sources


def _validate_identifier(cls_name: str) -> None:
  if not isinstance(cls_name, str) or not _PY_IDENTIFIER_RE.fullmatch(cls_name):
    raise ValueError(
      f"State class __name__ must be a valid Python identifier; got: {cls_name!r}"
    )


def _make_wrapper_class(state_cls, plan_module):
  """Synthesize _StateWrapper(nn.Module) carrying state: state_cls."""
  import torch
  import torch.nn as nn

  plan_file = getattr(plan_module, "__file__", None)
  plan_dir = os.path.dirname(os.path.realpath(plan_file)) if plan_file else None

  cls_name = state_cls.__name__
  _validate_identifier(cls_name)

  if not _is_user_named_tuple(state_cls, plan_dir):
    raise ValueError(
      f"Cannot serialize state of type {cls_name!r}: only user-defined "
      f"NamedTuple classes declared at module scope in your plan are "
      f"supported as server-state types."
    )

  nt_sources = _collect_user_named_tuple_sources(plan_module, plan_dir)

  preamble = (
    "import torch\n"
    "import torch.nn as nn\n"
    "from typing import Dict, NamedTuple, List, Optional, Tuple\n"
    "from ifed.metrics import MetricsBundle\n"
    "\n"
  )
  body = (
    f"class _StateWrapper(nn.Module):\n"
    f"    state: {cls_name}\n"
    f"    def __init__(self, state: {cls_name}):\n"
    f"        super().__init__()\n"
    f"        self.state = state\n"
    f"    @torch.jit.export\n"
    f"    def get_state(self) -> {cls_name}:\n"
    f"        return self.state\n"
  )
  full_source = preamble + "\n\n".join(nt_sources) + "\n\n" + body

  cache_dir = os.path.join(tempfile.gettempdir(), "ifed-state-wrapper")
  os.makedirs(cache_dir, mode=0o700, exist_ok=True)
  try:
    os.chmod(cache_dir, 0o700)
  except OSError:
    pass

  with tempfile.NamedTemporaryFile(
    mode="w", suffix=".py", delete=False, dir=cache_dir
  ) as f:
    f.write(full_source)
    tmp_path = f.name
  try:
    os.chmod(tmp_path, 0o600)
  except OSError:
    pass

  mod_name = f"_ifed_state_wrapper_{cls_name}_{os.path.basename(tmp_path)}"
  spec = importlib.util.spec_from_file_location(mod_name, tmp_path)
  mod = importlib.util.module_from_spec(spec)
  sys.modules[mod_name] = mod
  spec.loader.exec_module(mod)
  return getattr(mod, "_StateWrapper")
