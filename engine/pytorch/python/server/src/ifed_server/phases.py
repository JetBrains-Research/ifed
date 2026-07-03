"""Server-side phase runner.

Two server-plan formats:

- **Module plans** (`*.py` files): callbacks looked up on the merged plan
  module. Server states are written as torch.jit zip archives (scripted
  _StateWrapper); both that and the agent's IFED single-blob archive
  (magic + pickle) produced by the C++ bridge are readable.
- **Pickled plans** (`callbacks.pkl`): the four callbacks
  (init/prepare/aggregate/finalize) arrive as one cloudpickled dict,
  submitted by an interactive-task client. Cloudpickled state classes have
  no importable source, so every state this path writes uses the IFED
  single-blob format (magic + torch pickle) — the same format the C++
  bridge reads and writes.

Trust model: unpickling `callbacks.pkl` executes task-owner code — the same
trust boundary as importing the task owner's plan `.py` modules; both run
inside the sandboxed server engine."""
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

# cap agent-supplied list sizes, e.g. metric histograms; tensors are bounded by the byte cap
MAX_STATE_LIST_ELEMENTS = 1_000_000

_SERVER_CALLBACKS = ("init", "prepare", "aggregate", "finalize")

CALLBACKS_NAME = "callbacks.pkl"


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
_IFED_VERSION = 1
# Pickled-plan server-side states (server/inter/aggr + interactive round I/O):
# cloudpickle payload. Only Python reads these; the C++ bridge never sees them.
_CPKL_MAGIC = b"IFCP"


def _to_cpu(value):
  """Move all tensors in a state tree to CPU (mirrors the C++ writer)."""
  import torch

  if isinstance(value, torch.Tensor):
    return value.detach().cpu()
  if isinstance(value, tuple):
    moved = [_to_cpu(v) for v in value]
    return type(value)(*moved) if hasattr(value, "_fields") else tuple(moved)
  if isinstance(value, list):
    return [_to_cpu(v) for v in value]
  if isinstance(value, dict):
    return {k: _to_cpu(v) for k, v in value.items()}
  return value


def _write_blob(path, magic, payload):
  parent = os.path.dirname(os.path.abspath(path))
  if parent:
    os.makedirs(parent, exist_ok=True)
  tmp = path + ".tmp"
  for p in (path, tmp):
    if os.path.islink(p):
      raise ValueError(f"refusing to write through a symlink at {p}")
  with open(tmp, "wb") as f:
    f.write(magic)
    f.write(_IFED_VERSION.to_bytes(4, "little"))
    f.write(payload)
  os.replace(tmp, path)


def _save_state_blob(state, path):
  """Write a Python-side state as a cloudpickle blob (magic + cloudpickle).

  Used by the pickled-callbacks path for the states only Python touches
  (server/inter/aggr and the interactive round input/result): cloudpickled
  state classes have no importable source, so the torch.jit _StateWrapper
  route is unavailable, and cloudpickle handles arbitrary structures
  (including empty containers, which torch's pickler cannot type).
  """
  import cloudpickle

  _write_blob(path, _CPKL_MAGIC, cloudpickle.dumps(_to_cpu(state), protocol=4))


def _save_agent_state_blob(state, path):
  """Write the agent-bound state as an IFED single-blob (magic + torch pickle).

  This is the one pickled-path state the C++ bridge must read, so it uses the
  bridge's own wire format. torch's pickler cannot infer element types for
  empty containers — the prepare callback must use non-empty placeholders
  (e.g. ``MetricsBundle(scalars={"_": 0.0}, histograms={"_": [0.0]})``).
  """
  import torch

  try:
    payload = bytes(torch._C._pickle_save(_to_cpu(state)))
  except TypeError as e:
    raise ValueError(
      "prepare() returned an agent state that torch cannot pickle. Empty "
      "dicts/lists are the usual cause (their element type cannot be "
      "inferred); use non-empty placeholders, e.g. "
      'MetricsBundle(scalars={"_": 0.0}, histograms={"_": [0.0]}).'
    ) from e
  _write_blob(path, _IFED_MAGIC, payload)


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
  elif magic == _CPKL_MAGIC:
    # Pickled-plan Python-side state. Trust boundary: written either by this
    # engine or by the task owner's client — the same principal whose pickled
    # callbacks already execute here.
    import pickle

    with open(path, "rb") as f:
      buf = f.read()
    if len(buf) < _IFED_HEADER_SIZE:
      raise ValueError(
        f"State file at '{path}' has IFCP magic but is shorter than "
        f"the {_IFED_HEADER_SIZE}-byte header."
      )
    loaded = pickle.loads(buf[_IFED_HEADER_SIZE:])
  else:
    raise ValueError(
      f"unrecognized state file format at {path}; magic={magic!r}"
    )

  if expected_cls is None:
    return loaded
  result = _reconstruct_state(loaded, expected_cls, path)
  n = _total_list_elements(result)
  if n > MAX_STATE_LIST_ELEMENTS:
    raise ValueError(
      f"state at {path!r} exceeds list-element budget: {n} > {MAX_STATE_LIST_ELEMENTS}"
    )
  return result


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


def _reconstruct_state(value, expected_cls, path):
  # nested NamedTuples flatten to plain tuples through jit; rebuild by type
  if not _is_namedtuple_type(expected_cls):
    return value
  # cloudpickle blobs preserve the NamedTuple class; field-compatible
  # instances (e.g. the same class pickled by value) pass through rebuilt.
  if type(value) is expected_cls:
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


def _param_type_of(func, func_name, param_index=0):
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


def _get_param_type(plan, func_name, param_index=0):
  func = getattr(plan, func_name, None)
  if func is None:
    raise ValueError(f"Plan module does not define function '{func_name}'")
  return _param_type_of(func, func_name, param_index)


def _agent_state_cls_of(func):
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


def _resolve_agent_state_cls(plan):
  func = getattr(plan, "aggregate", None)
  if func is None:
    raise ValueError("Plan module does not define function 'aggregate'")
  return _agent_state_cls_of(func)


def load_plan_callbacks(server_path):
  """Load a pickled server plan (`callbacks.pkl`), or None for module plans.

  The pickle is produced by the interactive-task client (cloudpickle) and
  contains a dict with the four lifecycle callbacks. Unpickling executes
  task-owner code — the same trust boundary as importing plan `.py` modules.
  """
  import pickle

  server_path = os.path.realpath(server_path)
  server_dir = os.path.dirname(server_path) if os.path.isfile(server_path) else server_path
  pkl_path = os.path.join(server_dir, CALLBACKS_NAME)
  if not os.path.exists(pkl_path):
    return None
  with open(pkl_path, "rb") as f:
    callbacks = pickle.load(f)
  if not isinstance(callbacks, dict):
    raise ValueError(f"{CALLBACKS_NAME} must contain a dict, got {type(callbacks).__name__}")
  unknown = set(callbacks) - set(_SERVER_CALLBACKS)
  if unknown:
    raise ValueError(f"{CALLBACKS_NAME} contains unknown callbacks: {sorted(unknown)}")
  for name in ("prepare", "aggregate", "finalize"):
    if not callable(callbacks.get(name)):
      raise ValueError(f"{CALLBACKS_NAME} is missing required callback '{name}'")
  return callbacks


def _run_phase_callbacks(phase, callbacks, context):
  if phase == "init":
    init = callbacks.get("init")
    if not callable(init):
      raise ValueError(f"{CALLBACKS_NAME} does not define 'init'; the task must provide an initial state")
    state = init(None)
    _save_state_blob(state, context["server_state_path"])
  elif phase == "prepare":
    prepare = callbacks["prepare"]
    server_state_type = _param_type_of(prepare, "prepare", 0)
    server_state = _load_state(context["server_state_path"], server_state_type)
    agent_state, inter_state = prepare(server_state)
    _save_agent_state_blob(agent_state, context["agent_state_path"])
    _save_state_blob(inter_state, context["inter_state_path"])
  elif phase == "aggregate":
    aggregate = callbacks["aggregate"]
    agent_state_cls = _agent_state_cls_of(aggregate)
    agent_states = [_load_state(p, agent_state_cls) for p in context["agent_state_paths"]]
    aggr_state = aggregate(agent_states)
    _save_state_blob(aggr_state, context["aggr_state_path"])
  elif phase == "finalize":
    finalize = callbacks["finalize"]
    aggr_type = _param_type_of(finalize, "finalize", 0)
    inter_type = _param_type_of(finalize, "finalize", 1)
    aggr_state = _load_state(context["aggr_state_path"], aggr_type)
    inter_state = _load_state(context["inter_state_path"], inter_type)
    server_state = finalize(aggr_state, inter_state)
    _save_state_blob(server_state, context["server_state_path"])
  else:
    raise ValueError(f"Unknown phase: {phase}")


def run_phase(phase, server_path, context_json_str):
  context = json.loads(context_json_str)

  callbacks = load_plan_callbacks(server_path)
  if callbacks is not None:
    _run_phase_callbacks(phase, callbacks, context)
    return

  plan = load_plan_module(server_path)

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
