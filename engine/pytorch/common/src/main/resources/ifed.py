"""
AUTO-GENERATED — do not edit.
"""

import json
import inspect
import os
import tempfile
import types
from typing import Any, Generic, NamedTuple, Optional, TypeVar, get_type_hints

import torch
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

  def __init__(
    self,
    optimizer: _OptimizerBase,
    local_epochs: int = 1,
    batch_size: int = 32,
  ):
    self.optimizer = optimizer
    self.local_epochs = local_epochs
    self.batch_size = batch_size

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


def _build_config_json(model_class, config: FederateConfig, datasets: dict) -> dict:
  """Build the full config JSON by inspecting model forward/loss signatures."""
  # Inspect forward() and loss() for Dataset-typed params
  forward_bindings = _inspect_dataset_params(model_class.forward)
  loss_bindings = _inspect_dataset_params(model_class.loss)

  forward_params = [ds_cls.__name__ for _, ds_cls in forward_bindings]
  loss_params = [ds_cls.__name__ for _, ds_cls in loss_bindings]

  # Collect all referenced Dataset classes
  all_ds_classes = {}
  for _, ds_cls in forward_bindings + loss_bindings:
    all_ds_classes[ds_cls.__name__] = ds_cls

  # Verify that all dataset kwargs correspond to a Dataset class referenced
  # in the model's forward/loss signatures.
  for ds_name in datasets:
    if ds_name not in all_ds_classes:
      raise ValueError(
        f"Dataset keyword argument '{ds_name}' is not referenced in "
        f"forward() or loss() signatures of the model class. "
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

  for _ in range(local_epochs):
    indices = torch.randperm(num_records)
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
