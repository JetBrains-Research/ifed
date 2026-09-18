"""Phase adapters — the callables a compiled plan bundle carries.

They own the state format, so it travels with the plan rather than living in the ABI.

Every state is an 8-byte magic header followed by a payload:

- ``IFED`` + torch pickle — the agent-bound state, the one the C++ bridge reads.
- ``CPKL`` + cloudpickle — server, inter and aggregate states, which only Python
  touches, so they carry arbitrary structures and survive state classes that have
  no importable source.
- ``PK\x03\x04`` — legacy scripted ``_StateWrapper`` archives, still readable.
"""
import inspect
import json
import os
import types
from typing import Any, Union, get_args, get_origin, get_type_hints

import torch

# module scope, not call time: a call-time import would run on the reader, which has no ifed
from ifed.server import _envelope_of
from ifed._torchscript import load as jit_load
from ifed._wire import (
  CODEC_NAME,
  CPKL_MAGIC,
  IFED_MAGIC,
  ZIP_MAGIC,
  payload_of,
  save_agent_state,
  save_python_state,
)

MAX_STATE_FILE_BYTES = 16 * 1024 * 1024 * 1024

# cap agent-supplied list sizes, e.g. metric histograms (Python lists amplify ~16x in RAM)
MAX_STATE_LIST_ELEMENTS = 1_000_000

# cap total tensor elements: a low-byte-width tensor (int8/bool) packs far more elements into the
# byte budget than fp16/32 and amplifies on upcast during aggregation. Bound to the 2-byte-dtype
# equivalent of the byte cap, so any fp16/32/64 state that fits the byte cap still loads.
MAX_STATE_TENSOR_ELEMENTS = MAX_STATE_FILE_BYTES // 2


def _is_namedtuple_type(obj) -> bool:
  return isinstance(obj, type) and issubclass(obj, tuple) and hasattr(obj, "_fields")


def _write_metrics_sink(path, envelope):
  tmp = path + ".tmp"
  for p in (path, tmp):
    if os.path.islink(p):
      raise ValueError(f"refusing to write through a symlink at {p}")
  with open(tmp, "w") as f:
    json.dump(envelope, f, allow_nan=False)
  os.replace(tmp, path)


def _load_state(path, expected_cls=None):
  size = os.path.getsize(path)
  if size > MAX_STATE_FILE_BYTES:
    raise ValueError(
      f"state file too large: {size} bytes (cap: {MAX_STATE_FILE_BYTES})"
    )
  with open(path, "rb") as f:
    magic = f.read(4)

  if magic == ZIP_MAGIC:
    module = jit_load(path, map_location="cpu")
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
  elif magic == IFED_MAGIC:
    loaded = torch._C._pickle_load_obj(payload_of(path, IFED_MAGIC))
  elif magic == CPKL_MAGIC:
    import cloudpickle

    # unpickling runs plan-owner code, the same trust the callbacks already carry
    loaded = cloudpickle.loads(payload_of(path, CPKL_MAGIC))
  else:
    raise ValueError(
      f"unrecognized state file format at {path}; magic={magic!r}"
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


def _load_agent_state(path, expected_cls):
  loaded = _load_state(path)
  try:
    result = _validate_agent_value(loaded, expected_cls, getattr(expected_cls, "__name__", "state"))
  except ValueError as error:
    raise ValueError(f"Invalid agent state at {path!r}: {error}") from error
  _enforce_element_budgets(result, path)
  return result


def _validate_agent_value(value, hint, field):
  if hint is Any:
    return value
  if hint is float and type(value) in (int, float):
    try:
      return float(value)
    except OverflowError:
      raise ValueError(f"{field}: integer is too large for float") from None
  if hint in (int, bool, str, type(None)) and type(value) is hint:
    return value
  if hint is torch.Tensor and isinstance(value, torch.Tensor):
    return value

  origin, args = get_origin(hint), get_args(hint)
  if origin in (Union, types.UnionType):
    if value is None and type(None) in args:
      return None
    choices = [choice for choice in args if choice is not type(None)]
    if len(choices) == 1:
      return _validate_agent_value(value, choices[0], field)
    for choice in choices:
      try:
        return _validate_agent_value(value, choice, field)
      except ValueError:
        pass
  elif _is_namedtuple_type(hint) and isinstance(value, (tuple, list)):
    if len(value) != len(hint._fields):
      raise ValueError(f"{field}: expected {len(hint._fields)} fields, got {len(value)}")
    try:
      hints = get_type_hints(hint)
    except Exception as error:
      raise ValueError(f"{field}: could not resolve field annotations") from error
    if any(name not in hints for name in hint._fields):
      raise ValueError(f"{field}: every state field needs a type annotation")
    return hint(*[
      _validate_agent_value(item, hints[name], f"{field}.{name}")
      for name, item in zip(hint._fields, value)
    ])
  elif origin is list and len(args) == 1 and type(value) is list:
    return [_validate_agent_value(item, args[0], f"{field}[{i}]")
            for i, item in enumerate(value)]
  elif origin is dict and len(args) == 2 and type(value) is dict:
    result = {}
    for key, item in value.items():
      key = _validate_agent_value(key, args[0], f"{field}.<key>")
      result[key] = _validate_agent_value(item, args[1], f"{field}[{repr(key)[:80]}]")
    return result
  elif origin is tuple and isinstance(value, tuple):
    if len(args) == 2 and args[1] is Ellipsis:
      args = (args[0],) * len(value)
    if len(value) != len(args):
      raise ValueError(f"{field}: expected {len(args)} tuple elements, got {len(value)}")
    return tuple(_validate_agent_value(item, item_type, f"{field}[{i}]")
                 for i, (item, item_type) in enumerate(zip(value, args)))

  expected = getattr(origin or hint, "__name__", str(hint))
  raise ValueError(f"{field}: expected {expected}, got {type(value).__name__}")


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


def _get_param_type(func, param_index=0):
  name = getattr(func, "__name__", "callback")
  try:
    hints = get_type_hints(func)
  except Exception as e:
    raise ValueError(f"Failed to resolve type hints for {name}(): {e}") from e
  params = list(inspect.signature(func).parameters.values())
  if param_index >= len(params):
    raise ValueError(f"{name}() has no parameter at index {param_index}")
  result = hints.get(params[param_index].name)
  if result is None:
    raise ValueError(f"{name}() parameter '{params[param_index].name}' has no type annotation")
  return result


def _resolve_agent_state_cls(aggregate):
  ann = _get_param_type(aggregate, 0)
  args = getattr(ann, "__args__", None)
  if not args:
    raise ValueError(
      f"aggregate() first parameter must be a generic type (e.g., list[AgentState]); got {ann!r}"
    )
  return args[0]


class _Adapter:
  """One phase of a compiled plan, called by the ABI with paths the executor chose."""

  def __init__(self, callback):
    self.callback = callback

  def __call__(self, plan_dir, paths, channel, sink) -> None:
    self.run(plan_dir, paths)
    if sink is None:
      return
    envelope = _envelope_of(channel)
    if envelope["scalars"] or envelope["histograms"]:
      _write_metrics_sink(sink, envelope)


class Prepare(_Adapter):
  def run(self, plan_dir, paths) -> None:
    server_state = _load_state(paths["server_state_path"], _get_param_type(self.callback, 0))
    agent_state, inter_state = self.callback(server_state)
    save_agent_state(agent_state, paths["agent_state_path"], os.path.join(plan_dir, CODEC_NAME))
    save_python_state(inter_state, paths["inter_state_path"])


class Aggregate(_Adapter):
  def run(self, plan_dir, paths) -> None:
    agent_state_cls = _resolve_agent_state_cls(self.callback)
    agent_states = [_load_agent_state(p, agent_state_cls) for p in paths["agent_state_paths"]]
    save_python_state(self.callback(agent_states), paths["aggr_state_path"])


class Finalize(_Adapter):
  def run(self, plan_dir, paths) -> None:
    aggr_state = _load_state(paths["aggr_state_path"], _get_param_type(self.callback, 0))
    inter_state = _load_state(paths["inter_state_path"], _get_param_type(self.callback, 1))
    save_python_state(self.callback(aggr_state, inter_state), paths["server_state_path"])


BY_PHASE = {"prepare": Prepare, "aggregate": Aggregate, "finalize": Finalize}
