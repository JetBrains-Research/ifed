"""Server-side phase runner. Writes server state as a torch.jit zip archive
(scripted _StateWrapper); reads both that and the agent's IFED single-blob
archive (magic + pickle) produced by the C++ bridge."""
import contextlib
import importlib.util
import inspect
import json
import os
import pathlib
import sys
import types
from typing import get_type_hints

import torch


_plan_cache = {}

MAX_STATE_FILE_BYTES = 16 * 1024 * 1024 * 1024

_SERVER_CALLBACKS = ("init", "prepare", "aggregate", "finalize")


def _is_namedtuple_type(obj) -> bool:
  return isinstance(obj, type) and issubclass(obj, tuple) and hasattr(obj, "_fields")


def load_plan_module(server_path):
  server_path = os.path.realpath(server_path)
  server_dir = os.path.dirname(server_path) if os.path.isfile(server_path) else server_path
  py_files = sorted(
    str(p) for p in pathlib.Path(server_dir).glob("*.py")
    if not p.name.startswith("_")
  )
  cache_key = server_dir
  if not py_files:
    raise ValueError(f"No plan modules found in '{server_dir}': expected at least one .py file defining the server callbacks.")
  mtime = max(os.path.getmtime(f) for f in py_files)
  cached = _plan_cache.get(cache_key)
  if cached and cached[0] == mtime:
    return cached[1]
  _evict_stale_plan_modules(server_dir)
  if server_dir not in sys.path:
    sys.path.insert(0, server_dir)
  merged = types.ModuleType(f"_ifed_server_{hash(server_dir) & 0xFFFFFFFF:08x}")
  origin = {}
  for py_file in py_files:
    mod_name = pathlib.Path(py_file).stem
    existing = sys.modules.get(mod_name)
    existing_file = getattr(existing, "__file__", None) if existing is not None else None
    # reuse a module already imported by a sibling so re-exports keep object identity
    if existing_file and os.path.realpath(existing_file) == os.path.realpath(py_file):
      mod = existing
    else:
      spec = importlib.util.spec_from_file_location(mod_name, py_file)
      mod = importlib.util.module_from_spec(spec)
      sys.modules[mod_name] = mod
      spec.loader.exec_module(mod)
    base = os.path.basename(py_file)
    for name in dir(mod):
      if name.startswith("_"):
        continue
      obj = getattr(mod, name)
      if name in origin:
        prev = getattr(merged, name)
        # Only callbacks (looked up by name) and state NamedTuples (enumerated
        # via dir()) are consumed through the merged module; an incidental
        # helper defined in two files resolves via each callback's own globals,
        # so its collision is harmless.
        if prev is not obj and (
          name in _SERVER_CALLBACKS
          or _is_namedtuple_type(obj) or _is_namedtuple_type(prev)
        ):
          raise ValueError(
            f"Conflicting definition of '{name}' in {origin[name]} and {base}; "
            f"each plan callback and state type may be defined in only one plan module."
          )
        continue
      setattr(merged, name, obj)
      origin[name] = base
  merged.__file__ = os.path.join(server_dir, "__init__.py")
  _plan_cache[cache_key] = (mtime, merged)
  return merged


def _evict_stale_plan_modules(current_plan_dir):
  stale_paths = []
  for name, mod in list(sys.modules.items()):
    f = getattr(mod, "__file__", None)
    if not f:
      continue
    f = os.path.realpath(f)
    if "/server-plan" in f and not f.startswith(current_plan_dir + os.sep):
      del sys.modules[name]
      d = os.path.dirname(f)
      if d not in stale_paths:
        stale_paths.append(d)
  for d in stale_paths:
    if d in sys.path:
      sys.path.remove(d)


def _save_state(state, path, plan_module=None):
  parent = os.path.dirname(os.path.abspath(path))
  if parent:
    os.makedirs(parent, exist_ok=True)
  tmp = path + ".tmp"
  for p in (path, tmp):
    if os.path.islink(p):
      raise ValueError(
        f"refusing to write through a symlink at {p}"
      )
  from ifed_server.state import _make_wrapper_class
  cls = type(state)
  wrapper_cls = _make_wrapper_class(cls, plan_module)
  scripted = torch.jit.script(wrapper_cls(state))
  torch.jit.save(scripted, tmp)
  os.replace(tmp, path)


_ZIP_MAGIC = b"PK\x03\x04"
_IFED_MAGIC = b"IFED"
_IFED_HEADER_SIZE = 8


def _load_state(path, expected_cls=None):
  size = os.path.getsize(path)
  if size > MAX_STATE_FILE_BYTES:
    raise ValueError(
      f"state file too large: {size} bytes (cap: {MAX_STATE_FILE_BYTES})"
    )
  with open(path, "rb") as f:
    magic = f.read(4)

  if magic == _ZIP_MAGIC:
    module = torch.jit.load(path, map_location="cpu")
    original_name = getattr(module, "original_name", None)
    if original_name != "_StateWrapper":
      raise ValueError(
        f"Untrusted state archive contains unexpected module class: {original_name}"
      )
    if not hasattr(module, "state"):
      raise ValueError(
        "Untrusted state archive must expose a 'state' attribute"
      )
    loaded = module.get_state()
  elif magic == _IFED_MAGIC:
    with open(path, "rb") as f:
      buf = f.read()
    if len(buf) < _IFED_HEADER_SIZE:
      raise ValueError(
        f"State file at '{path}' has IFED magic but is shorter than "
        f"the {_IFED_HEADER_SIZE}-byte header."
      )
    loaded = torch._C._pickle_load_obj(buf[_IFED_HEADER_SIZE:])
  else:
    raise ValueError(
      f"unrecognized state file format at {path}; magic={magic!r}"
    )

  if expected_cls is None:
    return loaded
  if isinstance(expected_cls, type) and issubclass(expected_cls, tuple) and hasattr(expected_cls, "_fields"):
    try:
      return expected_cls(*loaded)
    except Exception:
      raise ValueError(
        f"Failed to reconstruct {expected_cls.__name__} from loaded state at "
        f"'{path}'. Loaded type was {type(loaded).__name__}; expected positional "
        f"fields {list(expected_cls._fields)}."
      )
  return loaded


def _get_param_type(plan, func_name, param_index=0):
  func = getattr(plan, func_name, None)
  if func is None:
    raise ValueError(f"Plan module does not define function '{func_name}'")
  try:
    hints = get_type_hints(func)
  except Exception as e:
    raise ValueError(f"Failed to resolve type hints for {func_name}(): {e}") from e
  params = list(inspect.signature(func).parameters.values())
  if param_index >= len(params):
    raise ValueError(f"{func_name}() has no parameter at index {param_index}")
  result = hints.get(params[param_index].name)
  if result is None:
    raise ValueError(f"{func_name}() parameter '{params[param_index].name}' has no type annotation")
  return result


def _resolve_agent_state_cls(plan):
  func = getattr(plan, "aggregate", None)
  if func is None:
    raise ValueError("Plan module does not define function 'aggregate'")
  try:
    hints = get_type_hints(func)
  except Exception as e:
    raise ValueError(f"Failed to resolve type hints for aggregate(): {e}") from e
  params = list(inspect.signature(func).parameters.values())
  if not params:
    raise ValueError("aggregate() must have at least one parameter")
  ann = hints.get(params[0].name)
  if ann is None:
    raise ValueError(f"aggregate() parameter '{params[0].name}' has no type annotation")
  args = getattr(ann, "__args__", None)
  if not args:
    raise ValueError(f"aggregate() parameter '{params[0].name}' must be a generic type (e.g., list[AgentState])")
  return args[0]


@contextlib.contextmanager
def _metrics_sink(context):
  path = context.get("metrics_path")
  if path is None:
    yield
    return
  from ifed.metrics import _set_metrics_sink
  _set_metrics_sink(path)
  try:
    yield
  finally:
    _set_metrics_sink(None)


def run_phase(phase, server_path, context_json_str):
  context = json.loads(context_json_str)
  plan = load_plan_module(server_path)

  if phase == "init":
    state = plan.init(None)
    _save_state(state, context["server_state_path"], plan)
  elif phase == "prepare":
    server_state_type = _get_param_type(plan, "prepare", 0)
    server_state = _load_state(context["server_state_path"], server_state_type)
    with _metrics_sink(context):
      agent_state, inter_state = plan.prepare(server_state)
    _save_state(agent_state, context["agent_state_path"], plan)
    _save_state(inter_state, context["inter_state_path"], plan)
  elif phase == "aggregate":
    agent_state_cls = _resolve_agent_state_cls(plan)
    agent_states = [_load_state(p, agent_state_cls) for p in context["agent_state_paths"]]
    with _metrics_sink(context):
      aggr_state = plan.aggregate(agent_states)
    _save_state(aggr_state, context["aggr_state_path"], plan)
  elif phase == "finalize":
    aggr_type = _get_param_type(plan, "finalize", 0)
    inter_type = _get_param_type(plan, "finalize", 1)
    aggr_state = _load_state(context["aggr_state_path"], aggr_type)
    inter_state = _load_state(context["inter_state_path"], inter_type)
    with _metrics_sink(context):
      server_state = plan.finalize(aggr_state, inter_state)
    _save_state(server_state, context["server_state_path"], plan)
  else:
    raise ValueError(f"Unknown phase: {phase}")
