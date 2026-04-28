"""
AUTO-GENERATED — do not edit.
"""

import dataclasses
import json
import inspect
import os
import tempfile
import types
from dataclasses import dataclass
from typing import Any, Generic, NamedTuple, Optional, TypeVar, get_type_hints

import torch
import torch.nn as nn
from safetensors.torch import load_file, save_file

T = TypeVar("T")


# ---------------------------------------------------------------------------
# Field / State descriptors
# ---------------------------------------------------------------------------

class Field:
  """Descriptor for Dataset fields.

  Use the lowercase ``field()`` factory to create instances::

      class Iris(Dataset):
        sepal_length = field(float)
        species = field(int)
        embedding = field(float, size=128)
  """

  name: str
  field_type: type
  owner: type
  size: int | None

  def __init__(self, dtype: type = float, size: int | None = None):
    self.dtype = dtype
    self.size = size
    self.field_type = Any  # set properly by __set_name__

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
    """Number of elements this field contributes to the input tensor."""
    return self.size if self.size else 1

  def __repr__(self) -> str:
    size_str = f", size={self.size}" if self.size else ""
    return f"field({self.owner.__name__}.{self.name}: {getattr(self.field_type, '__name__', self.field_type)}{size_str})"


class State:
  """Descriptor for builder state variables (not data fields)."""

  name: str
  owner: type

  def __init__(self, dtype: type = int):
    self.dtype = dtype

  def __set_name__(self, owner: type, name: str) -> None:
    self.name = name
    self.owner = owner

  def __get__(self, obj: Any, objtype: type | None = None) -> Any:
    if obj is None:
      return self
    return obj.__dict__.get(self.name, self.dtype())

  def __set__(self, obj: Any, value: Any) -> None:
    obj.__dict__[self.name] = value


def field(dtype: type = float, size: int | None = None) -> Any:
  """Create a record field descriptor.

  Args:
    dtype: Python type (float, int).
    size: Number of elements per record. None for scalars, 128 for 128-element vectors, etc.
  """
  return Field(dtype=dtype, size=size)


def state(dtype: type = int) -> Any:
  """Create a builder state descriptor (not a data field)."""
  return State(dtype=dtype)


# ---------------------------------------------------------------------------
# Dataset base class
# ---------------------------------------------------------------------------

class _DatasetMeta(type):
  """Metaclass that auto-generates a .Record NamedTuple on Dataset subclasses."""
  def __new__(mcs, name, bases, namespace):
    cls = super().__new__(mcs, name, bases, namespace)
    # Skip the base Dataset class itself
    if name == "Dataset" and not any(isinstance(b, _DatasetMeta) for b in bases):
      return cls
    # Collect field() descriptors (not state())
    field_names = []
    for attr_name, attr_val in namespace.items():
      if isinstance(attr_val, Field):
        field_names.append(attr_name)
    # Create .Record as a NamedTuple
    if field_names:
      record_cls = NamedTuple(name, [(fn, torch.Tensor) for fn in field_names])
      record_cls.__qualname__ = f"{name}.Record"
      record_cls.__module__ = namespace.get("__module__", __name__)
      cls.Record = record_cls
    return cls


class Dataset(metaclass=_DatasetMeta):
  """Base class for dataset definitions.

  Subclass and declare fields::

      class Iris(Dataset):
        sepal_length = field(float)
        sepal_width = field(float)
        petal_length = field(float)
        petal_width = field(float)
        species = field(int)

  The metaclass auto-generates ``Iris.Record`` as a NamedTuple with the
  same field names, for use in builders and test data.

  The class itself represents the batch-level dataset (fields as tensors).
  """
  Record = None  # overridden by metaclass

  @classmethod
  def _get_fields(cls) -> list[Field]:
    """Return all Field descriptors on this Dataset subclass."""
    result = []
    for name in vars(cls):
      val = getattr(cls, name)
      if isinstance(val, Field):
        result.append(val)
    return result

  @classmethod
  def _get_states(cls) -> list[State]:
    """Return all State descriptors on this Dataset subclass."""
    result = []
    for name in vars(cls):
      val = getattr(cls, name)
      if isinstance(val, State):
        result.append(val)
    return result


# ---------------------------------------------------------------------------
# Optimizer namespace — IDE: type ``Optimizer.`` to discover
# ---------------------------------------------------------------------------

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
  """Available optimizers.  Usage: ``Optimizer.Sgd(lr=0.01)``."""
  Sgd = _Sgd
  Adam = _Adam
  AdamW = _AdamW


# ---------------------------------------------------------------------------
# Frozen parameter detection
# ---------------------------------------------------------------------------

def _coalesce_prefixes(
  frozen_names: list[str], all_names: list[str]
) -> tuple[list[str], list[str]]:
  """Group frozen param names into the smallest set of submodule prefixes.

  Returns a pair ``(prefixes, exacts)`` where:

  - ``prefixes`` holds dotted top-level prefixes ending with ``.`` (e.g.
    ``"ref_model."``). A prefix is emitted when every parameter whose name
    starts with ``top.`` is frozen — so the C++ side can drop them all
    with a single prefix check.
  - ``exacts`` holds full, dot-free parameter names that were frozen and
    could NOT be coalesced into a prefix. These are matched by EXACT
    equality on the C++ side to avoid prefix-collision attacks (a
    top-level frozen param named ``w`` must NOT shadow a trainable param
    named ``weight``).

  All emitted entries are validated — empty, whitespace-only or structurally
  ambiguous names raise ``ValueError`` so a malicious plan cannot smuggle a
  universal match through (see security review W1 / CRIT-1 / CRIT-3).

  Example::

      frozen_names = ["ref_model.fc.weight", "ref_model.fc.bias"]
      all_names    = ["policy.fc.weight", "policy.fc.bias",
                      "ref_model.fc.weight", "ref_model.fc.bias"]
      -> (["ref_model."], [])
  """
  # Validate inputs up front: empty / blank names would collapse into a
  # match-everything rule downstream (see CRIT-1).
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

  # Group all param names by top-level prefix (the first dot-separated token).
  # Names without a dot live at the root — they are candidates for the exact
  # list only, never a prefix.
  top_to_all: dict[str, list[str]] = {}
  for name in all_names:
    if "." in name:
      top = name.split(".", 1)[0]
      top_to_all.setdefault(top, []).append(name)

  coalesced_tops: set[str] = set()
  for top, names in top_to_all.items():
    # Coalesce this top-level prefix if every param under it is frozen.
    if all(n in frozen_set for n in names):
      coalesced_tops.add(top)

  prefixes: list[str] = []
  for top in sorted(coalesced_tops):
    if top == "" or top.strip() == "":
      # Defensive: top-level key should never be empty because names with an
      # empty top were explicitly skipped above, but guard anyway.
      raise ValueError(
        "Refusing to emit an empty prefix — this would match every parameter."
      )
    prefixes.append(f"{top}.")

  # For frozen names NOT covered by any coalesced top-level prefix, emit as
  # exact-match entries. Note we emit the FULL path (with dots) — matching is
  # by equality on the C++ side, so "w" cannot shadow "weight".
  exacts: list[str] = []
  for name in frozen_names:
    if "." in name:
      top = name.split(".", 1)[0]
      if top in coalesced_tops:
        continue
      # Frozen leaf under a non-fully-frozen top: emit exact full path.
      exacts.append(name)
    else:
      # Root-level frozen param (no dot): emit exact.
      exacts.append(name)

  # Deduplicate while preserving order.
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
  """Return ``(prefixes, exacts)`` describing frozen parameters.

  See :func:`_coalesce_prefixes` for the exact contract. Empty lists mean
  no frozen submodules or leaves.
  """
  all_names: list[str] = []
  frozen_names: list[str] = []
  for name, param in model.named_parameters():
    all_names.append(name)
    if not param.requires_grad:
      frozen_names.append(name)
  return _coalesce_prefixes(frozen_names, all_names)


# ---------------------------------------------------------------------------
# FederateConfig
# ---------------------------------------------------------------------------

_DTYPE_MAP = {
  torch.float32: "float32",
  torch.float64: "float64",
  torch.int32: "int32",
  torch.int64: "int64",
}

_PYTHON_TYPE_TO_DTYPE = {
  float: "float32",
  int: "int64",
}


class FederateConfig:
  """Training configuration for a federated task."""

  # Default 4 GiB. Big enough for legitimate workloads (N=100k, W=1024
  # is ~400 MiB) but small enough that pathological wide contexts at
  # N=1M raise a clear error long before the agent OOMs. Configurable
  # per plan via the constructor argument below.
  DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES = 4_000_000_000

  def __init__(
    self,
    optimizer: _OptimizerBase,
    local_epochs: int = 1,
    batch_size: int = 32,
    preprocess_cache: bool = False,
    preprocess_context_size_limit_bytes: int = DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES,
  ):
    self.optimizer = optimizer
    self.local_epochs = local_epochs
    self.batch_size = batch_size
    self.preprocess_cache = preprocess_cache
    self.preprocess_context_size_limit_bytes = preprocess_context_size_limit_bytes

  def _to_json(self, datasets: dict = None, forward_params: list = None, loss_params: list = None) -> dict:
    """Serialize to the JSON format expected by the native training CLI."""
    result = {
      "optimizer": self.optimizer._to_json(),
      "local_epochs": self.local_epochs,
      "batch_size": self.batch_size,
    }
    if datasets is not None:
      result["datasets"] = datasets
    if forward_params is not None:
      result["forward_params"] = forward_params
    if loss_params is not None:
      result["loss_params"] = loss_params
    return result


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


# ---------------------------------------------------------------------------
# Record → safetensors conversion
# ---------------------------------------------------------------------------

def _records_to_safetensors(records: list, path: str) -> None:
  """Convert a list of NamedTuple record instances to a safetensors file."""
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


# ---------------------------------------------------------------------------
# federate() — local eager-mode training
# ---------------------------------------------------------------------------

def _inspect_dataset_params(method) -> list[tuple[str, type]]:
  """Inspect a method's type annotations for Dataset-typed parameters.

  Returns list of (param_name, dataset_class) for params annotated with a Dataset subclass.
  """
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
  """Return the class declared as ``preprocess(self, ...) -> X``'s return
  annotation, or None if the model has no preprocess method.

  Single source of truth for the context type: there is no marker decorator
  to look up — whatever ``preprocess`` returns IS the context class.
  """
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
  """Validate the preprocess return class — must be a @dataclass with all
  fields typed ``torch.Tensor``.

  Mirrors the strict check in compile_plan.py::_validate_preprocess_return_class
  so eager-mode plans fail with the same diagnostic as compiled plans, instead
  of crashing later with a confusing TypeError or producing silently wrong
  results.
  """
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


def _build_config_json(model_class, config: FederateConfig, datasets: dict) -> dict:
  """Build the full config JSON by inspecting model forward/loss signatures."""
  # Inspect forward() and loss() for Dataset-typed params
  forward_bindings = _inspect_dataset_params(model_class.forward)
  loss_bindings = _inspect_dataset_params(model_class.loss)

  forward_params = [ds_cls.__name__ for _, ds_cls in forward_bindings]
  loss_params = [ds_cls.__name__ for _, ds_cls in loss_bindings]

  # Collect all referenced Dataset classes — including any datasets only
  # referenced by preprocess() so plans whose auxiliary datasets feed
  # ONLY into preprocess() are accepted as valid kwargs.
  preprocess_bindings: list[tuple[str, type]] = []
  if hasattr(model_class, "preprocess") and callable(getattr(model_class, "preprocess")):
    preprocess_bindings = _inspect_dataset_params(model_class.preprocess)

  all_ds_classes = {}
  for _, ds_cls in forward_bindings + loss_bindings + preprocess_bindings:
    all_ds_classes[ds_cls.__name__] = ds_cls

  # Verify that all dataset kwargs correspond to a Dataset class referenced
  # in the model's forward/loss/preprocess signatures.
  for ds_name in datasets:
    if ds_name not in all_ds_classes:
      raise ValueError(
        f"Dataset keyword argument '{ds_name}' is not referenced in "
        f"forward(), loss(), or preprocess() signatures of the model class. "
        f"Expected one of: {list(all_ds_classes.keys())}"
      )

  # Build datasets config from Dataset class fields
  datasets_json = {}
  for ds_name, ds_cls in all_ds_classes.items():
    fields_list = []
    for f in ds_cls._get_fields():
      fields_list.append(_field_to_json(f))
    datasets_json[ds_name] = {"fields": fields_list}

  return config._to_json(
    datasets=datasets_json,
    forward_params=forward_params,
    loss_params=loss_params,
  )


def federate(model_class: type, agent_state: Any, **datasets: list) -> Any:
  """Run one round of local training.

  Args:
    model_class: an ``nn.Module`` subclass with ``config()``, ``forward()``, ``loss()`` methods.
    agent_state: dict of ``str -> Tensor`` (model weights from server).
    **datasets: keyword arguments mapping dataset names to record lists,
                e.g. ``federate(..., Iris=iris_data)`` or
                ``federate(..., Features=feat_data, Extra=extra_data)``.

  Returns:
    Updated agent state as a ``dict[str, Tensor]``.

  RL / preprocess path
  --------------------
  If ``model_class`` defines a ``preprocess(self, data) -> Ctx`` method whose
  return annotation is a ``@dataclass`` with ``torch.Tensor`` fields,
  ``federate()`` runs preprocess once over the full dataset under
  ``torch.no_grad()``, then passes a per-batch context instance as an extra
  keyword argument to ``loss()``. Data and context stay row-synchronous via
  a shared per-epoch permutation.

  Note on ``preprocess_cache``: this flag is a no-op in eager mode. Each
  ``federate()`` call is self-contained — there is no "across iterations"
  scope in local testing, so preprocess always runs fresh.
  """
  if not datasets:
    raise ValueError("At least one dataset must be provided as a keyword argument")
  if not hasattr(model_class, 'loss'):
    raise TypeError(f"Model class '{model_class.__name__}' must define a loss() method")
  if not hasattr(model_class, 'federate'):
    raise TypeError(f"Model class '{model_class.__name__}' must define a federate() staticmethod")

  config = model_class.federate()

  # Build config JSON (validates dataset kwargs against model signatures)
  config_json = _build_config_json(model_class, config, datasets)

  # --- Eager-mode local execution ---
  # The model's forward()/loss() use Dataset-typed annotations (e.g. `data: Iris`)
  # which TorchScript cannot handle without source rewriting (done in compile_plan.py
  # for production). For local testing we run in eager mode instead: instantiate the
  # model, load datasets as attribute-accessible namespaces, and call forward/loss
  # directly in Python.
  model = model_class()
  model.load_state_dict(agent_state)

  # Inspect forward/loss bindings to know which datasets map to which params
  forward_bindings = _inspect_dataset_params(model_class.forward)
  loss_bindings = _inspect_dataset_params(model_class.loss)

  # Detect optional preprocess() + loss context param (RL path). The context
  # class is whatever preprocess() returns — single source of truth.
  preprocess_return_cls = _get_preprocess_return_class(model_class)
  has_preprocess = preprocess_return_cls is not None
  preprocess_bindings: list[tuple[str, type]] = []
  loss_ctx_param: str | None = None
  if has_preprocess:
    preprocess_bindings = _inspect_dataset_params(model_class.preprocess)
    _validate_preprocess_return_class_eager(preprocess_return_cls)

    # Find the loss parameter annotated with the exact preprocess return class.
    # Position 2 (i.e. the param right after `output`) must match by identity;
    # any other shape is a mismatch / out-of-order / missing-context.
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

  # Materialize record lists into namespace objects (data.field_name access)
  with tempfile.TemporaryDirectory() as tmp:
    ds_namespaces = {}
    for ds_name, ds_records in datasets.items():
      ds_path = os.path.join(tmp, f"{ds_name}.safetensors")
      _records_to_safetensors(ds_records, ds_path)
      ds_namespaces[ds_name] = types.SimpleNamespace(**load_file(ds_path))

  batch_size = config.batch_size
  local_epochs = config.local_epochs

  # Determine number of records from first dataset
  first_ns = next(iter(ds_namespaces.values()))
  first_tensor = next(iter(first_ns.__dict__.values()))
  num_records = first_tensor.shape[0]

  optimizer_cfg = config.optimizer
  opt = _create_optimizer(model, optimizer_cfg)

  # --- Preprocess (RL path) ---
  # Run preprocess once over the FULL dataset under no_grad, capture the
  # returned context dataclass. Each of its fields is a [N, ...] tensor
  # that we slice per batch alongside the data.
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
    # Expose each field of the returned context as a column tensor we can
    # slice by batch index later. Use dataclasses.fields() so we reliably
    # iterate the declared context fields in declaration order.
    context_columns = {}
    if dataclasses.is_dataclass(ctx_full):
      ctx_field_names = [f.name for f in dataclasses.fields(ctx_full)]
    else:
      # Not a dataclass (validation rejects this earlier, but be lenient) —
      # fall back to instance __dict__ inspection.
      ctx_field_names = list(ctx_full.__dict__.keys())
    # Track total tensor bytes accumulated so far. Mirrors the chunked check
    # in the C++ training loop: fail fast when the in-memory context blows
    # past the configurable byte limit, before peak memory grows further.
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
        # Scalar / non-tensor fields are copied verbatim into each batch ctx.
        # Not typical for RL contexts (advantage/old_value are tensors), but
        # we preserve whatever the user returned.
        context_columns[f_name] = val

  for _ in range(local_epochs):
    # Shuffle only when preprocess/context is in play. Supervised eager mode
    # keeps fixed-order batches to match the C++ Phase D training loop.
    if has_preprocess:
      indices = torch.randperm(num_records)
    else:
      indices = torch.arange(num_records)
    for start in range(0, num_records, batch_size):
      batch_idx = indices[start:start + batch_size]

      # Build forward kwargs: param_name -> namespace of batch slices
      forward_kwargs = {}
      for param_name, ds_cls in forward_bindings:
        ns = ds_namespaces[ds_cls.__name__]
        batch_dict = {k: v[batch_idx] for k, v in ns.__dict__.items()}
        forward_kwargs[param_name] = types.SimpleNamespace(**batch_dict)

      output = model.forward(**forward_kwargs)

      # Build loss kwargs: param_name -> namespace of batch slices
      loss_kwargs = {}
      for param_name, ds_cls in loss_bindings:
        ns = ds_namespaces[ds_cls.__name__]
        batch_dict = {k: v[batch_idx] for k, v in ns.__dict__.items()}
        loss_kwargs[param_name] = types.SimpleNamespace(**batch_dict)

      # RL path: slice the preprocess-produced context synchronously with
      # data (same batch_idx) and pass it to loss by keyword. The context
      # stays as a typed dataclass instance in eager mode — NO dict rewriting
      # happens here (unlike the compiled TorchScript path).
      if has_preprocess:
        batch_ctx_fields = {}
        for f_name, col in context_columns.items():
          if isinstance(col, torch.Tensor):
            batch_ctx_fields[f_name] = col[batch_idx]
          else:
            batch_ctx_fields[f_name] = col
        loss_kwargs[loss_ctx_param] = context_cls(**batch_ctx_fields)

      loss = model.loss(output, **loss_kwargs)

      opt.zero_grad()
      loss.backward()
      opt.step()

  return {k: v.detach().clone() for k, v in model.state_dict().items()}


def _create_optimizer(model, optimizer_cfg: _OptimizerBase):
  """Create a PyTorch optimizer from the config object."""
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
