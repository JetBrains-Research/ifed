"""ifed runtime — user-facing helpers for federated PyTorch plans.

Mirrors the surface declared in ``ifed.pyi``; keep both in sync.
"""

import dataclasses
import importlib.util
import inspect
import os
import re
import sys
import tempfile
import textwrap
import types
from dataclasses import dataclass
from enum import IntFlag
from typing import Any, Dict, NamedTuple, Optional, Union, get_type_hints

import torch
import torch.nn as nn
from safetensors.torch import load_file, save_file


class EvalStage(IntFlag):
  BEFORE_TRAIN = 1
  AFTER_EPOCH = 2
  AFTER_TRAIN = 4


@torch.jit.script
class StringColumn:
  offsets: torch.Tensor
  data: torch.Tensor

  def __init__(self, offsets: torch.Tensor, data: torch.Tensor):
    self.offsets = offsets
    self.data = data

  def lengths(self) -> torch.Tensor:
    return self.offsets[1:] - self.offsets[:-1]

  def __len__(self) -> int:
    return self.offsets.size(0) - 1


class Field:
  """Descriptor for Dataset fields."""

  name: str
  field_type: type
  owner: type
  size: int | None

  def __init__(self, dtype: type = float, size: int | None = None):
    self.dtype = dtype
    self.size = size
    self.field_type = Any  # bound by __set_name__

  def __set_name__(self, owner: type, name: str) -> None:
    self.name = name
    self.owner = owner
    self.field_type = self.dtype

  def __get__(self, obj: Any, objtype: type | None = None) -> Any:
    if obj is None:
      return self
    return obj.__dict__.get(self.name)

  def __set__(self, obj: Any, value: Any) -> None:
    obj.__dict__[self.name] = value

  @property
  def width(self) -> int:
    return self.size if self.size else 1

  def __repr__(self) -> str:
    size_str = f", size={self.size}" if self.size else ""
    return f"field({self.owner.__name__}.{self.name}: {getattr(self.field_type, '__name__', self.field_type)}{size_str})"


class _TypeDescriptor:
  """Shorthand type descriptor: ``Float``, ``Int``, ``Float[4]``."""

  def __init__(self, dtype: type):
    self.dtype = dtype

  def __getitem__(self, size: int) -> Field:
    return Field(dtype=self.dtype, size=size)


Int = _TypeDescriptor(int)
Float = _TypeDescriptor(float)
Bool = _TypeDescriptor(bool)
String = _TypeDescriptor(str)


class FieldRef:
  __slots__ = ("name", "dtype", "value")

  def __init__(self, name: str, dtype: type, value: "torch.Tensor"):
    self.name = name
    self.dtype = dtype
    self.value = value

  def __repr__(self) -> str:
    return f"FieldRef({self.name!r}, {self.dtype.__name__}, shape={list(self.value.shape)})"


class StringFieldRef:
  __slots__ = ("name", "value")

  def __init__(self, name: str, value: "StringColumn"):
    self.name = name
    self.value = value

  def __repr__(self) -> str:
    return f"StringFieldRef({self.name!r}, len={len(self.value)})"


class _DatasetMeta(type):
  """Auto-generates a ``.Record`` NamedTuple on Dataset subclasses."""
  def __new__(mcs, name, bases, namespace):
    cls = super().__new__(mcs, name, bases, namespace)
    if name == "Dataset" and not any(isinstance(b, _DatasetMeta) for b in bases):
      return cls
    for attr_name, attr_val in list(namespace.items()):
      if isinstance(attr_val, _TypeDescriptor):
        f = Field(dtype=attr_val.dtype)
        namespace[attr_name] = f
        setattr(cls, attr_name, f)
        f.__set_name__(cls, attr_name)
    field_names = []
    for attr_name, attr_val in namespace.items():
      if isinstance(attr_val, Field):
        field_names.append(attr_name)
    if field_names:
      record_cls = NamedTuple(name, [(fn, torch.Tensor) for fn in field_names])
      record_cls.__qualname__ = f"{name}.Record"
      record_cls.__module__ = namespace.get("__module__", __name__)
      cls.Record = record_cls
    return cls


class Dataset(metaclass=_DatasetMeta):
  """Base class for dataset definitions; metaclass synthesizes ``.Record``."""
  Record = None

  @classmethod
  def _get_fields(cls) -> list[Field]:
    result = []
    for name in vars(cls):
      val = getattr(cls, name)
      if isinstance(val, Field):
        result.append(val)
    return result

  def fields(self) -> list[FieldRef]:
    """All columns — declared fields plus any dynamic columns set at construction."""
    result = []
    for f in self._get_fields():
      val = getattr(self, f.name, None)
      if val is not None:
        result.append(FieldRef(f.name, f.dtype, val))
    for name, val in self.__dict__.items():
      if isinstance(val, torch.Tensor) and not any(f.name == name for f in self._get_fields()):
        result.append(FieldRef(name, float, val))
    return result

  def string_fields(self) -> list[StringFieldRef]:
    result = []
    for name, val in self.__dict__.items():
      if isinstance(val, StringColumn):
        result.append(StringFieldRef(name, val))
    return result


class _OptimizerBase:
  _type = ""
  def _to_json(self) -> dict: raise NotImplementedError


class _Sgd(_OptimizerBase):
  _type = "sgd"

  def __init__(self, lr: float = 0.01, momentum: float = 0.0, weight_decay: float = 0.0):
    self.lr = lr
    self.momentum = momentum
    self.weight_decay = weight_decay

  def _to_json(self) -> dict:
    return {
      "type": self._type,
      "lr": self.lr,
      "params": {"momentum": self.momentum, "weight_decay": self.weight_decay},
    }


class _Adam(_OptimizerBase):
  _type = "adam"

  def __init__(self, lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.0):
    self.lr = lr
    self.beta1 = beta1
    self.beta2 = beta2
    self.weight_decay = weight_decay

  def _to_json(self) -> dict:
    return {
      "type": self._type,
      "lr": self.lr,
      "params": {"beta1": self.beta1, "beta2": self.beta2, "weight_decay": self.weight_decay},
    }


class _AdamW(_OptimizerBase):
  _type = "adamw"

  def __init__(self, lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.01):
    self.lr = lr
    self.beta1 = beta1
    self.beta2 = beta2
    self.weight_decay = weight_decay

  def _to_json(self) -> dict:
    return {
      "type": self._type,
      "lr": self.lr,
      "params": {"beta1": self.beta1, "beta2": self.beta2, "weight_decay": self.weight_decay},
    }


class Optimizer:
  """Available optimizers. Usage: ``Optimizer.Sgd(lr=0.01)``."""
  Sgd = _Sgd
  Adam = _Adam
  AdamW = _AdamW


class Flow:
  """Training flow selector for ``FederateConfig(flow=...)``.

  ``federate()`` must be pure — the framework may invoke it more than once
  per iteration; non-determinism desyncs trainer-vs-dump mode and corrupts
  aggregated state.
  """

  @dataclass
  class Train:
    optimizer: Optional[_OptimizerBase] = None
    local_epochs: int = 1
    shuffle: bool = True
    evaluate: Optional["Flow.Train.Evaluate"] = None

    @dataclass
    class Evaluate:
      stage: "EvalStage"
      dataset_frac: float

    def _to_json(self) -> dict:
      result = {
        "kind": "train",
        "optimizer": self.optimizer._to_json() if self.optimizer is not None else None,
        "local_epochs": int(self.local_epochs),
        "shuffle": bool(self.shuffle),
      }
      if self.evaluate is not None:
        result["evaluate"] = {
          "stage": int(self.evaluate.stage),
          "dataset_frac": float(self.evaluate.dataset_frac),
        }
      return result

  @dataclass
  class Evaluate:
    """One no-grad forward pass; no SGD."""

    def _to_json(self) -> dict:
      return {"kind": "evaluate"}


def _coalesce_prefixes(
  frozen_names: list[str], all_names: list[str]
) -> tuple[list[str], list[str]]:
  """Group frozen param names into the smallest set of submodule prefixes.

  Returns ``(prefixes, exacts)``: ``prefixes`` covers fully-frozen submodules
  (``"ref_model."``); ``exacts`` are full param paths that could not be
  coalesced. Exact match on the C++ side prevents top-level ``w`` from
  shadowing trainable ``weight``. Empty/blank names raise ``ValueError`` so
  a malicious plan cannot smuggle a universal match.
  """
  for n in frozen_names:
    if not isinstance(n, str) or n == "" or n.strip() == "":
      raise ValueError(
        f"Frozen parameter name must be a non-empty, non-blank string; got {n!r}."
      )
  for n in all_names:
    if not isinstance(n, str) or n == "" or n.strip() == "":
      raise ValueError(
        f"Model parameter name must be a non-empty, non-blank string; got {n!r}."
      )

  if not frozen_names:
    return [], []

  frozen_set = set(frozen_names)

  top_to_all: dict[str, list[str]] = {}
  for name in all_names:
    if "." in name:
      top = name.split(".", 1)[0]
      top_to_all.setdefault(top, []).append(name)

  coalesced_tops: set[str] = set()
  for top, names in top_to_all.items():
    if all(n in frozen_set for n in names):
      coalesced_tops.add(top)

  prefixes: list[str] = []
  for top in sorted(coalesced_tops):
    if top == "" or top.strip() == "":
      raise ValueError(
        "Refusing to emit an empty prefix — this would match every parameter."
      )
    prefixes.append(f"{top}.")

  exacts: list[str] = []
  for name in frozen_names:
    if "." in name:
      top = name.split(".", 1)[0]
      if top in coalesced_tops:
        continue
      exacts.append(name)
    else:
      exacts.append(name)

  prefixes = _dedup(prefixes)
  exacts = _dedup(exacts)
  return prefixes, exacts


def _dedup(items: list[str]) -> list[str]:
  seen: set[str] = set()
  out: list[str] = []
  for x in items:
    if x not in seen:
      seen.add(x)
      out.append(x)
  return out


def _detect_frozen_param_prefixes(
  model: "nn.Module",
) -> tuple[list[str], list[str]]:
  """Return ``(prefixes, exacts)`` for frozen parameters; see ``_coalesce_prefixes``."""
  all_names: list[str] = []
  frozen_names: list[str] = []
  for name, param in model.named_parameters():
    all_names.append(name)
    if not param.requires_grad:
      frozen_names.append(name)
  return _coalesce_prefixes(frozen_names, all_names)


def _is_frozen(param_name: str, prefixes: list[str], exacts: list[str]) -> bool:
  """Compile-time mirror of starts_with_any / name_equals_any used by the AST
  rewriter to elide frozen params from load/dump bodies."""
  for prefix in prefixes:
    if not prefix:
      continue
    if param_name.startswith(prefix):
      return True
  for exact in exacts:
    if not exact:
      continue
    if param_name == exact:
      return True
  return False


_DTYPE_MAP = {
  torch.float32: "float32",
  torch.float64: "float64",
  torch.int32: "int32",
  torch.int64: "int64",
}

_PYTHON_TYPE_TO_DTYPE = {
  float: "float32",
  int: "int64",
  str: "int8",
}


class FederateConfig:
  """Training configuration for a federated task.

  ``federate()`` must be pure: the framework may invoke it more than once
  per iteration.
  """

  DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES = 4_000_000_000

  def __init__(
    self,
    flow: Union["Flow.Train", "Flow.Evaluate"],
    batch_size: int = 32,
    preprocess_cache: bool = False,
    preprocess_context_size_limit_bytes: int = DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES,
  ):
    if not isinstance(flow, (Flow.Train, Flow.Evaluate)):
      raise TypeError(
        f"FederateConfig.flow must be Flow.Train or Flow.Evaluate; got "
        f"{type(flow).__name__}."
      )
    _validate_flow(flow)
    self.flow = flow
    self.batch_size = batch_size
    self.preprocess_cache = preprocess_cache
    self.preprocess_context_size_limit_bytes = preprocess_context_size_limit_bytes

  def _to_json(
    self,
    datasets: dict = None,
    forward_params: list = None,
    loss_params: list = None,
  ) -> dict:
    flow_json = self.flow._to_json()
    result = {
      "flow": flow_json,
      "batch_size": self.batch_size,
    }
    if datasets is not None:
      result["datasets"] = datasets
    if forward_params is not None:
      result["forward_params"] = forward_params
    if loss_params is not None:
      result["loss_params"] = loss_params
    return result


def _validate_flow(flow: Union["Flow.Train", "Flow.Evaluate"]) -> None:
  if isinstance(flow, Flow.Evaluate):
    return
  if flow.optimizer is None and flow.local_epochs != 1:
    raise ValueError(
      "Flow.Train(optimizer=None) (FedSGD) requires local_epochs == 1; "
      f"gradient accumulation across epochs without an optimizer.step() is "
      f"meaningless (got local_epochs={flow.local_epochs})."
    )
  if flow.evaluate is not None:
    ev = flow.evaluate
    if not (0.0 < ev.dataset_frac < 1.0):
      raise ValueError(
        f"Flow.Train.Evaluate.dataset_frac must be in (0, 1); got {ev.dataset_frac}."
      )
    stage_int = int(ev.stage)
    if stage_int < 1 or stage_int > 7:
      raise ValueError(
        f"Flow.Train.Evaluate.stage must be a bitmask in 1..7; got {stage_int}."
      )


def _field_to_json(f: Field) -> dict:
  ft = f.field_type
  if ft == torch.Tensor:
    dtype = "float32"
  elif ft in _PYTHON_TYPE_TO_DTYPE:
    dtype = _PYTHON_TYPE_TO_DTYPE[ft]
  elif hasattr(ft, 'dtype'):
    dtype = _DTYPE_MAP.get(ft.dtype, "float32")
  else:
    dtype = "float32"
  result = {"name": f.name, "dtype": dtype}
  if f.size:
    result["dims"] = [f.size]
  return result


def _records_to_safetensors(records: list, path: str) -> None:
  if not records:
    raise ValueError("Dataset must contain at least one record")

  record_cls = type(records[0])
  if not hasattr(record_cls, '_fields'):
    raise ValueError("Record class must be a NamedTuple with _fields")
  field_names = list(record_cls._fields)
  if not field_names:
    raise ValueError("Record class has no fields")

  columns: dict[str, list] = {name: [] for name in field_names}
  for rec in records:
    for name in field_names:
      columns[name].append(getattr(rec, name))

  tensors: dict[str, torch.Tensor] = {}
  for name, values in columns.items():
    if isinstance(values[0], torch.Tensor):
      tensors[name] = torch.stack(values)
    elif isinstance(values[0], (int, float)):
      dtype = torch.int64 if isinstance(values[0], int) else torch.float32
      tensors[name] = torch.tensor(values, dtype=dtype)
    else:
      raise ValueError(f"Unsupported field type for '{name}': {type(values[0])}")

  save_file(tensors, path)


def _inspect_dataset_params(method) -> list[tuple[str, type]]:
  """Return [(param_name, dataset_class), ...] for Dataset-annotated params."""
  hints = get_type_hints(method)
  sig = inspect.signature(method)
  result = []
  for name, param in sig.parameters.items():
    if name == "self":
      continue
    hint = hints.get(name)
    if hint is not None and isinstance(hint, _DatasetMeta) and issubclass(hint, Dataset):
      result.append((name, hint))
  return result


def _get_preprocess_return_class(model_class) -> type | None:
  """Return preprocess()'s declared return class — the single source of truth
  for the context type."""
  if not hasattr(model_class, "preprocess"):
    return None
  method = getattr(model_class, "preprocess")
  if not callable(method):
    return None
  try:
    hints = get_type_hints(method)
  except Exception:
    return None
  return_hint = hints.get("return")
  if isinstance(return_hint, type):
    return return_hint
  return None


def _validate_preprocess_return_class_eager(cls: type) -> None:
  """Mirror compile_plan.py's preprocess return-class check so eager-mode
  plans fail with the same diagnostic as compiled plans."""
  if not dataclasses.is_dataclass(cls):
    raise ValueError(
      f"preprocess() return class '{cls.__name__}' must be a @dataclass "
      f"with all fields typed torch.Tensor."
    )
  hints = get_type_hints(cls)
  for fld in dataclasses.fields(cls):
    hint = hints.get(fld.name)
    if hint is not torch.Tensor:
      raise ValueError(
        f"preprocess() return class '{cls.__name__}' field '{fld.name}' "
        f"has type {hint!r}; all fields must be typed torch.Tensor."
      )


def _validate_agent_state_class(cls: type) -> None:
  """User-defined AgentState/AggrState must be a NamedTuple — the framework
  constructs new instances by keyword during aggregation."""
  if not (isinstance(cls, type) and issubclass(cls, tuple) and hasattr(cls, "_fields")):
    raise ValueError(
      f"State class '{getattr(cls, '__name__', cls)}' must be a NamedTuple "
      f"(typed via `class State(NamedTuple): ...`). The framework "
      f"constructs new instances during aggregation, which requires a "
      f"NamedTuple shape."
    )


# load_params / dump_params have a Python implementation here (eager path)
# and an AST expansion in compile_plan.py (scripted path). User code calls
# the same names in both modes.

def load_params(model: nn.Module, params: Dict[str, torch.Tensor]) -> None:
  """strict=False tolerates name mismatches in either direction."""
  model.load_state_dict(params, strict=False)


def dump_params(model: nn.Module) -> Dict[str, torch.Tensor]:
  """Mode-locked: FedSGD ships gradients, all other flows ship weights.

  Reads ``model._ifed_flow`` (set by the trainer) rather than re-evaluating
  ``federate()`` — non-deterministic federate() would otherwise desync the
  trainer's mode from dump's mode (HIGH-1).
  """
  flow = getattr(model, "_ifed_flow", None)
  if flow is None:
    flow = type(model).federate().flow
  if isinstance(flow, Flow.Train) and flow.optimizer is None:
    return {n: p.grad.detach().clone()
            for n, p in model.named_parameters() if p.grad is not None}
  return {n: p.detach().clone() for n, p in model.named_parameters()}


def _build_config_json(model_class, config: FederateConfig, datasets: dict) -> dict:
  forward_bindings = _inspect_dataset_params(model_class.forward)
  loss_bindings = _inspect_dataset_params(model_class.loss)

  forward_params = [ds_cls.__name__ for _, ds_cls in forward_bindings]
  loss_params = [ds_cls.__name__ for _, ds_cls in loss_bindings]

  # Include preprocess()-only datasets so plans whose auxiliary datasets feed
  # only into preprocess are accepted as valid kwargs.
  preprocess_bindings: list[tuple[str, type]] = []
  if hasattr(model_class, "preprocess") and callable(getattr(model_class, "preprocess")):
    preprocess_bindings = _inspect_dataset_params(model_class.preprocess)

  all_ds_classes = {}
  for _, ds_cls in forward_bindings + loss_bindings + preprocess_bindings:
    all_ds_classes[ds_cls.__name__] = ds_cls

  for ds_name in datasets:
    if ds_name not in all_ds_classes:
      raise ValueError(
        f"Dataset keyword argument '{ds_name}' is not referenced in "
        f"forward(), loss(), or preprocess() signatures of the model class. "
        f"Expected one of: {list(all_ds_classes.keys())}"
      )

  datasets_json = {}
  for ds_name, ds_cls in all_ds_classes.items():
    fields_list = [_field_to_json(f) for f in ds_cls._get_fields()]
    datasets_json[ds_name] = {"fields": fields_list}

  return config._to_json(
    datasets=datasets_json,
    forward_params=forward_params,
    loss_params=loss_params,
  )


def federate(model_class: type, agent_state: Any, **datasets: list) -> Any:
  """Run one round of local training in eager (Python) mode.

  ``preprocess_cache`` is a no-op here — each call is self-contained.
  """
  if not datasets:
    raise ValueError("At least one dataset must be provided as a keyword argument")

  config = model_class.federate()
  if not isinstance(config, FederateConfig):
    raise ValueError(
      f"federate() must return FederateConfig, got {type(config).__name__}"
    )
  flow = config.flow
  _validate_flow(flow)

  config_json = _build_config_json(model_class, config, datasets)

  _validate_agent_state_class(type(agent_state))

  model = model_class()
  # Captured flow drives dump_params() mode; see HIGH-1.
  model._ifed_flow = flow
  model.load(agent_state)

  forward_bindings = _inspect_dataset_params(model_class.forward)
  loss_bindings = _inspect_dataset_params(model_class.loss)

  preprocess_return_cls = _get_preprocess_return_class(model_class)
  has_preprocess = preprocess_return_cls is not None
  preprocess_bindings: list[tuple[str, type]] = []
  loss_ctx_param: str | None = None
  if has_preprocess:
    preprocess_bindings = _inspect_dataset_params(model_class.preprocess)
    _validate_preprocess_return_class_eager(preprocess_return_cls)

    # Loss param right after `output` must be annotated with the preprocess
    # return class by identity — any other position is a contract error.
    loss_hints = get_type_hints(model_class.loss)
    loss_sig = inspect.signature(model_class.loss)
    loss_params = [
      (name, loss_hints.get(name))
      for name in loss_sig.parameters
      if name != "self"
    ]
    if len(loss_params) >= 2:
      ctx_name, ctx_hint = loss_params[1]
      is_dataset_at_pos1 = (
        isinstance(ctx_hint, _DatasetMeta) and issubclass(ctx_hint, Dataset)
      )
      if ctx_hint is preprocess_return_cls:
        loss_ctx_param = ctx_name
      elif not is_dataset_at_pos1:
        raise ValueError(
          f"Context type mismatch: {model_class.__name__}.loss parameter "
          f"'{ctx_name}' is annotated with "
          f"'{getattr(ctx_hint, '__name__', ctx_hint)}' but preprocess() "
          f"returns '{preprocess_return_cls.__name__}' — these must match."
        )
    if loss_ctx_param is None:
      raise TypeError(
        f"{model_class.__name__} defines preprocess() returning "
        f"'{preprocess_return_cls.__name__}', but loss() has no parameter "
        f"annotated with that class. Add a '<ctx>: {preprocess_return_cls.__name__}' "
        f"parameter immediately after 'output'."
      )

  with tempfile.TemporaryDirectory() as tmp:
    ds_namespaces = {}
    for ds_name, ds_records in datasets.items():
      ds_path = os.path.join(tmp, f"{ds_name}.safetensors")
      _records_to_safetensors(ds_records, ds_path)
      ds_namespaces[ds_name] = types.SimpleNamespace(**load_file(ds_path))

  batch_size = config.batch_size

  first_ns = next(iter(ds_namespaces.values()))
  first_tensor = next(iter(first_ns.__dict__.values()))
  num_records = first_tensor.shape[0]

  has_evaluate = (
    hasattr(model, "evaluate")
    and callable(getattr(model, "evaluate"))
    and not getattr(getattr(model, "evaluate"), "__isabstractmethod__", False)
  )

  if isinstance(flow, Flow.Evaluate):
    was_training = model.training
    model.eval()
    try:
      if not has_evaluate:
        raise ValueError(
          f"{model_class.__name__}: Flow.Evaluate requires the model "
          f"to define evaluate(self, output, data, stage: int) -> None."
        )
      with torch.no_grad():
        indices = torch.arange(num_records)
        for start in range(0, num_records, batch_size):
          batch_idx = indices[start:start + batch_size]
          forward_kwargs = _build_dataset_kwargs(forward_bindings, ds_namespaces, batch_idx)
          output = model.forward(**forward_kwargs)
          _call_evaluate(model, output, forward_kwargs, int(EvalStage.BEFORE_TRAIN))
    finally:
      if was_training:
        model.train()
    return model.dump()

  eval_cfg = flow.evaluate

  if eval_cfg is not None and not has_evaluate:
    raise ValueError(
      f"{model_class.__name__}: Flow.Train(evaluate=...) requires the model "
      f"to define evaluate(self, output, data, stage: int) -> None."
    )

  optimizer_cfg = flow.optimizer
  opt = _create_optimizer(model, optimizer_cfg) if optimizer_cfg is not None else None
  local_epochs = flow.local_epochs

  train_records = num_records
  test_start = num_records
  if eval_cfg is not None and eval_cfg.dataset_frac > 0:
    train_records = max(1, int(num_records * (1.0 - eval_cfg.dataset_frac)))
    test_start = train_records

  # RL path: run preprocess once under no_grad; each field becomes a [N, ...]
  # column we slice per batch synchronously with the data.
  context_columns: dict[str, torch.Tensor] | None = None
  context_cls: type | None = None
  if has_preprocess:
    preprocess_kwargs = {}
    for param_name, ds_cls in preprocess_bindings:
      ns = ds_namespaces[ds_cls.__name__]
      preprocess_kwargs[param_name] = types.SimpleNamespace(**ns.__dict__)

    was_training = model.training
    model.eval()
    try:
      with torch.no_grad():
        ctx_full = model.preprocess(**preprocess_kwargs)
    finally:
      if was_training:
        model.train()

    context_cls = type(ctx_full)
    context_columns = {}
    if dataclasses.is_dataclass(ctx_full):
      ctx_field_names = [f.name for f in dataclasses.fields(ctx_full)]
    else:
      ctx_field_names = list(ctx_full.__dict__.keys())
    ctx_size_limit = getattr(
      config, "preprocess_context_size_limit_bytes",
      FederateConfig.DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES,
    )
    accumulated_bytes = 0
    for f_name in ctx_field_names:
      val = getattr(ctx_full, f_name)
      if isinstance(val, torch.Tensor):
        accumulated_bytes += val.numel() * val.element_size()
        if accumulated_bytes > ctx_size_limit:
          raise RuntimeError(
            f"preprocess context size exceeded limit: {accumulated_bytes} bytes "
            f"> {ctx_size_limit} bytes (configurable via "
            f"FederateConfig.preprocess_context_size_limit_bytes)"
          )
        context_columns[f_name] = val.detach()
      else:
        context_columns[f_name] = val

  if eval_cfg is not None and (EvalStage.BEFORE_TRAIN & eval_cfg.stage):
    _eval_pass(model, batch_size, test_start, num_records, forward_bindings, ds_namespaces, int(EvalStage.BEFORE_TRAIN))

  # FedSGD: accumulate grads across batches; zero once.
  if opt is None:
    model.zero_grad(set_to_none=True)

  for _ in range(local_epochs):
    if flow.shuffle:
      indices = torch.randperm(train_records)
    else:
      indices = torch.arange(train_records)
    for start in range(0, train_records, batch_size):
      batch_idx = indices[start:start + batch_size]

      forward_kwargs = _build_dataset_kwargs(forward_bindings, ds_namespaces, batch_idx)
      output = model.forward(**forward_kwargs)

      loss_kwargs = _build_dataset_kwargs(loss_bindings, ds_namespaces, batch_idx)

      if has_preprocess:
        batch_ctx_fields = {}
        for f_name, col in context_columns.items():
          if isinstance(col, torch.Tensor):
            batch_ctx_fields[f_name] = col[batch_idx]
          else:
            batch_ctx_fields[f_name] = col
        loss_kwargs[loss_ctx_param] = context_cls(**batch_ctx_fields)

      loss = model.loss(output, **loss_kwargs)

      if opt is not None:
        opt.zero_grad()
      loss.backward()

      if opt is not None:
        opt.step()

    # AFTER_EPOCH
    if eval_cfg is not None and (EvalStage.AFTER_EPOCH & eval_cfg.stage):
      _eval_pass(model, batch_size, test_start, num_records, forward_bindings, ds_namespaces, int(EvalStage.AFTER_EPOCH))

  # Hygiene: clear grads after optimizer-driven training.
  if opt is not None:
    model.zero_grad(set_to_none=True)

  if eval_cfg is not None and (EvalStage.AFTER_TRAIN & eval_cfg.stage):
    _eval_pass(model, batch_size, test_start, num_records, forward_bindings, ds_namespaces, int(EvalStage.AFTER_TRAIN))

  return model.dump()


def _call_evaluate(model: nn.Module, output: torch.Tensor, forward_kwargs: dict, stage: int) -> None:
  with torch.no_grad():
    model.evaluate(output, **forward_kwargs, stage=stage)


def _eval_pass(model: nn.Module, batch_size: int, start: int, end: int,
               forward_bindings, ds_namespaces, stage: int) -> None:
  was_training = model.training
  model.eval()
  try:
    with torch.no_grad():
      indices = torch.arange(start, end)
      for batch_start in range(0, end - start, batch_size):
        batch_idx = indices[batch_start:batch_start + batch_size]
        forward_kwargs = _build_dataset_kwargs(forward_bindings, ds_namespaces, batch_idx)
        output = model.forward(**forward_kwargs)
        model.evaluate(output, **forward_kwargs, stage=stage)
  finally:
    if was_training:
      model.train()


def _build_dataset_kwargs(bindings, ds_namespaces, batch_idx):
  out = {}
  for param_name, ds_cls in bindings:
    ns = ds_namespaces[ds_cls.__name__]
    batch_dict = {k: v[batch_idx] for k, v in ns.__dict__.items()}
    out[param_name] = types.SimpleNamespace(**batch_dict)
  return out


def _create_optimizer(model, optimizer_cfg: _OptimizerBase):
  if isinstance(optimizer_cfg, _Sgd):
    return torch.optim.SGD(
      model.parameters(), lr=optimizer_cfg.lr,
      momentum=optimizer_cfg.momentum, weight_decay=optimizer_cfg.weight_decay,
    )
  elif isinstance(optimizer_cfg, _Adam):
    return torch.optim.Adam(
      model.parameters(), lr=optimizer_cfg.lr,
      betas=(optimizer_cfg.beta1, optimizer_cfg.beta2),
      weight_decay=optimizer_cfg.weight_decay,
    )
  elif isinstance(optimizer_cfg, _AdamW):
    return torch.optim.AdamW(
      model.parameters(), lr=optimizer_cfg.lr,
      betas=(optimizer_cfg.beta1, optimizer_cfg.beta2),
      weight_decay=optimizer_cfg.weight_decay,
    )
  else:
    raise ValueError(f"Unknown optimizer type: {type(optimizer_cfg)}")


# Internal helpers for synthesizing the ``_StateWrapper(nn.Module)`` carrying a
# user NamedTuple state, used by runner.py and compile_diagnostic.py to bridge
# Python NamedTuples into TorchScript zip-archives.

_PY_IDENTIFIER_RE = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")


_plan_dir: Optional[str] = None


def _is_user_named_tuple(cls) -> bool:
  if not isinstance(cls, type):
    return False
  if cls is tuple:
    return False
  if not (issubclass(cls, tuple) and hasattr(cls, "_fields")):
    return False
  module = getattr(cls, "__module__", None)
  is_plan_side = module == "plan"
  if not is_plan_side and _plan_dir is not None:
    try:
      source_file = inspect.getsourcefile(cls)
    except (OSError, TypeError):
      source_file = None
    if source_file:
      try:
        is_plan_side = (
          os.path.commonpath([_plan_dir, os.path.realpath(source_file)]) == _plan_dir
        )
      except ValueError:
        is_plan_side = False
  if not is_plan_side:
    return False
  qualname = getattr(cls, "__qualname__", "") or ""
  if qualname.endswith(".Record"):
    return False
  return True


def _named_tuple_field_classes(cls) -> list:
  try:
    hints = get_type_hints(cls)
  except Exception:
    return []
  out = []
  for hint in hints.values():
    if isinstance(hint, type) and _is_user_named_tuple(hint):
      out.append(hint)
      continue
    args = getattr(hint, "__args__", None)
    if args:
      for arg in args:
        if isinstance(arg, type) and _is_user_named_tuple(arg):
          out.append(arg)
  return out


def _collect_user_named_tuples(plan_module) -> list:
  """User NamedTuples in topological order (deps first)."""
  collected: list = []
  seen: set = set()
  for name in dir(plan_module):
    obj = getattr(plan_module, name, None)
    if not _is_user_named_tuple(obj):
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
    for d in _named_tuple_field_classes(c):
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


def _collect_user_named_tuple_sources(plan_module) -> list:
  ordered = _collect_user_named_tuples(plan_module)
  sources = []
  for c in ordered:
    try:
      src = textwrap.dedent(inspect.getsource(c))
    except (OSError, TypeError):
      continue
    sources.append(src)
  return sources


def _validate_identifier(cls_name: str) -> None:
  """Inject-guard: cls_name lands in synthesized exec'd source. A plan that
  sets ``AgentState.__name__`` to a hostile expression would otherwise run."""
  if not isinstance(cls_name, str) or not _PY_IDENTIFIER_RE.fullmatch(cls_name):
    raise ValueError(
      f"State class __name__ must be a valid Python identifier; got: {cls_name!r}"
    )


def _make_wrapper_class(state_cls, plan_module):
  """Synthesize ``_StateWrapper(nn.Module)`` carrying ``state: state_cls``.

  Source must live on disk for TorchScript's lazy ``inspect.getsource``;
  written to a 0o700 service-private temp dir so other processes cannot
  read embedded user NamedTuple sources.
  """
  global _plan_dir
  plan_file = getattr(plan_module, "__file__", None)
  if plan_file:
    _plan_dir = os.path.dirname(os.path.realpath(plan_file))

  cls_name = state_cls.__name__
  _validate_identifier(cls_name)

  if not _is_user_named_tuple(state_cls):
    raise ValueError(
      f"Cannot serialize state of type {cls_name!r}: only user-defined "
      f"NamedTuple classes declared at module scope in plan.py are "
      f"supported as server-state types."
    )

  nt_sources = _collect_user_named_tuple_sources(plan_module)

  preamble = (
    "import torch\n"
    "import torch.nn as nn\n"
    "from typing import Dict, NamedTuple, List, Optional, Tuple\n"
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
  # Keep module + source on disk for the wrapper class's lifetime;
  # torch.jit.script calls inspect.getsource lazily on first script().
  sys.modules[mod_name] = mod
  spec.loader.exec_module(mod)
  return getattr(mod, "_StateWrapper")
