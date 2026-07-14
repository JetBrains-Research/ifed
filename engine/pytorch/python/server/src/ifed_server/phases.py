"""Server-side phase runner. Writes server state as a torch.jit zip archive
(scripted _StateWrapper); reads both that and the agent's IFED single-blob
archive (magic + pickle) produced by the C++ bridge."""
import importlib.util
import inspect
import json
import os
import pathlib
import struct
import sys
import types
from typing import get_type_hints

import torch

from ifed._contract import IFED_MAGIC, IFED_HEADER_SIZE, STATE_ENVELOPE_FORMAT_MAJOR


_plan_cache = {}

MAX_STATE_FILE_BYTES = 16 * 1024 * 1024 * 1024

# cap agent-supplied list sizes, e.g. metric histograms (Python lists amplify ~16x in RAM)
MAX_STATE_LIST_ELEMENTS = 1_000_000

# cap total tensor elements: a low-byte-width tensor (int8/bool) packs far more elements into the
# byte budget than fp16/32 and amplifies on upcast during aggregation. Bound to the 2-byte-dtype
# equivalent of the byte cap, so any fp16/32/64 state that fits the byte cap still loads.
MAX_STATE_TENSOR_ELEMENTS = MAX_STATE_FILE_BYTES // 2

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


def _write_metrics_sink(path, envelope):
  tmp = path + ".tmp"
  for p in (path, tmp):
    if os.path.islink(p):
      raise ValueError(f"refusing to write through a symlink at {p}")
  with open(tmp, "w") as f:
    json.dump(envelope, f, allow_nan=False)
  os.replace(tmp, path)


_ZIP_MAGIC = b"PK\x03\x04"


def _load_state(path, expected_cls=None):
  size = os.path.getsize(path)
  if size > MAX_STATE_FILE_BYTES:
    raise ValueError(
      f"state file too large: {size} bytes (cap: {MAX_STATE_FILE_BYTES})"
    )
  with open(path, "rb") as f:
    head = f.read(max(len(_ZIP_MAGIC), len(IFED_MAGIC)))

  if head[:len(_ZIP_MAGIC)] == _ZIP_MAGIC:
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
  elif head[:len(IFED_MAGIC)] == IFED_MAGIC:
    with open(path, "rb") as f:
      buf = f.read()
    if len(buf) < IFED_HEADER_SIZE:
      raise ValueError(
        f"State file at '{path}' has IFED magic but is shorter than "
        f"the {IFED_HEADER_SIZE}-byte header."
      )
    # reject a newer producer's layout loudly rather than misread the payload
    version = struct.unpack("<I", buf[len(IFED_MAGIC):IFED_HEADER_SIZE])[0]
    if version > STATE_ENVELOPE_FORMAT_MAJOR:
      raise ValueError(
        f"agent state format version {version} is newer than this server "
        f"understands ({STATE_ENVELOPE_FORMAT_MAJOR}); upgrade the server."
      )
    loaded = torch._C._pickle_load_obj(buf[IFED_HEADER_SIZE:])
  else:
    raise ValueError(
      f"unrecognized state file format at {path}; magic={head!r}"
    )

  if expected_cls is None:
    return loaded
  result = _reconstruct_state(loaded, expected_cls, path)
  _enforce_element_budgets(result, path)
  return result


def _enforce_element_budgets(result, path):
  n = _total_list_elements(result)
  if n > MAX_STATE_LIST_ELEMENTS:
    raise ValueError(
      f"state at {path!r} exceeds list-element budget: {n} > {MAX_STATE_LIST_ELEMENTS}"
    )
  t = _total_tensor_elements(result)
  if t > MAX_STATE_TENSOR_ELEMENTS:
    raise ValueError(
      f"state at {path!r} exceeds tensor-element budget: {t} > {MAX_STATE_TENSOR_ELEMENTS}"
    )


def _total_list_elements(obj):
  total = 0
  if isinstance(obj, tuple):        # includes NamedTuple
    for x in obj:
      total += _total_list_elements(x)
  elif isinstance(obj, dict):
    for v in obj.values():
      total += _total_list_elements(v)
  elif isinstance(obj, list):
    total += len(obj)             # leaf list of scalars; count length, do not recurse into elements
  return total


def _total_tensor_elements(obj):
  if isinstance(obj, torch.Tensor):
    return obj.numel()
  total = 0
  if isinstance(obj, tuple):        # includes NamedTuple
    for x in obj:
      total += _total_tensor_elements(x)
  elif isinstance(obj, dict):
    for v in obj.values():
      total += _total_tensor_elements(v)
  elif isinstance(obj, list):
    for x in obj:
      total += _total_tensor_elements(x)
  return total


def _reconstruct_state(value, expected_cls, path):
  # nested NamedTuples flatten to plain tuples through jit; rebuild by type
  if not _is_namedtuple_type(expected_cls):
    return value

  def fail(reason):
    return ValueError(
      f"Failed to reconstruct {expected_cls.__name__} from loaded state at "
      f"'{path}': {reason}. Expected positional fields {list(expected_cls._fields)}."
    )

  if not isinstance(value, (tuple, list)):
    raise fail(f"loaded type was {type(value).__name__}")
  if len(value) != len(expected_cls._fields):
    raise fail(f"loaded tuple has {len(value)} elements, expected {len(expected_cls._fields)}")
  try:
    field_types = get_type_hints(expected_cls)
  except Exception:
    raise fail(f"type-hint resolution failed for {expected_cls.__name__}")
  rebuilt = []
  for field_name, field_value in zip(expected_cls._fields, value):
    field_type = field_types.get(field_name)
    if _is_namedtuple_type(field_type) and isinstance(field_value, (tuple, list)):
      rebuilt.append(_reconstruct_state(field_value, field_type, path))
    else:
      rebuilt.append(field_value)
  try:
    return expected_cls(*rebuilt)
  except Exception:
    raise fail(f"loaded type was {type(value).__name__}")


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


def run_phase(phase, server_path, context_json_str):
  from ifed import server as _ifed_server
  context = json.loads(context_json_str)
  plan = load_plan_module(server_path)

  sink = context.get("metrics_sink_path")
  if sink is not None:
    _ifed_server._begin()
  try:
    if phase == "init":
      state = plan.init(None)
      _save_state(state, context["server_state_path"], plan)
    elif phase == "prepare":
      server_state_type = _get_param_type(plan, "prepare", 0)
      server_state = _load_state(context["server_state_path"], server_state_type)
      agent_state, inter_state = plan.prepare(server_state)
      _save_state(agent_state, context["agent_state_path"], plan)
      _save_state(inter_state, context["inter_state_path"], plan)
    elif phase == "aggregate":
      agent_state_cls = _resolve_agent_state_cls(plan)
      agent_states = [_load_state(p, agent_state_cls) for p in context["agent_state_paths"]]
      aggr_state = plan.aggregate(agent_states)
      _save_state(aggr_state, context["aggr_state_path"], plan)
    elif phase == "finalize":
      aggr_type = _get_param_type(plan, "finalize", 0)
      inter_type = _get_param_type(plan, "finalize", 1)
      aggr_state = _load_state(context["aggr_state_path"], aggr_type)
      inter_state = _load_state(context["inter_state_path"], inter_type)
      server_state = plan.finalize(aggr_state, inter_state)
      _save_state(server_state, context["server_state_path"], plan)
    else:
      raise ValueError(f"Unknown phase: {phase}")
  finally:
    envelope = _ifed_server._end() if sink is not None else None
  if sink is not None and (envelope["scalars"] or envelope["histograms"]):
    _write_metrics_sink(sink, envelope)
