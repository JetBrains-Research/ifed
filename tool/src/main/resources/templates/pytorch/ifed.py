"""
AUTO-GENERATED — do not edit.
"""

import json
import os
import platform
import subprocess
import sys
import tempfile
from dataclasses import fields as dc_fields
from typing import Any, Generic, TypeVar, get_type_hints

import torch
from safetensors.torch import load_file, save_file

T = TypeVar("T")


# ---------------------------------------------------------------------------
# Field descriptor
# ---------------------------------------------------------------------------

class Field(Generic[T]):
  """Descriptor for record dataclass fields.

  Use the lowercase ``field()`` factory to create instances::

      @dataclass
      class IrisRecord:
        sepal_length: torch.Tensor = field()        # scalar
        species: int = field()                       # scalar int
        embedding: torch.Tensor = field(shape=[128]) # vector

  When accessed on the **class**, returns the descriptor itself (carrying
  ``name``, ``field_type``, ``owner``, and ``shape``).  When accessed on an
  **instance**, returns the stored value — so normal dataclass construction works.
  """

  name: str
  field_type: type
  owner: type
  shape: list[int] | None

  def __init__(self, shape: list[int] | None = None):
    self.shape = shape

  def __set_name__(self, owner: type, name: str) -> None:
    self.name = name
    self.owner = owner
    try:
      hints = get_type_hints(owner)
    except Exception:
      hints = {}
    self.field_type = hints.get(name, Any)

  def __get__(self, obj: Any, objtype: type | None = None) -> Any:
    if obj is None:
      return self
    return obj.__dict__.get(self.name)

  def __set__(self, obj: Any, value: Any) -> None:
    obj.__dict__[self.name] = value

  @property
  def width(self) -> int:
    """Number of elements this field contributes to the input tensor."""
    if self.shape is None or len(self.shape) == 0:
      return 1
    result = 1
    for d in self.shape:
      result *= d
    return result

  def __repr__(self) -> str:
    shape_str = f", shape={self.shape}" if self.shape else ""
    return f"field({self.owner.__name__}.{self.name}: {getattr(self.field_type, '__name__', self.field_type)}{shape_str})"


def field(shape: list[int] | None = None) -> Any:
  """Create a record field descriptor.

  Args:
    shape: Tensor shape per record. None or [] for scalars, [4] for 4-element vectors, etc.
  """
  return Field(shape=shape)


# ---------------------------------------------------------------------------
# Loss & Optimizer namespaces — IDE: type ``Loss.`` or ``Optimizer.`` to discover
# ---------------------------------------------------------------------------

class _LossBase:
  _key = ""
  def _compute(self, output, target): raise NotImplementedError

class _CrossEntropy(_LossBase):
  _key = "cross_entropy"
  def _compute(self, output, target):
    return torch.nn.functional.cross_entropy(output, target.long())

class _MSE(_LossBase):
  _key = "mse"
  def _compute(self, output, target):
    return torch.nn.functional.mse_loss(output.squeeze(), target.float())

class _BCEWithLogits(_LossBase):
  _key = "bce_with_logits"
  def _compute(self, output, target):
    return torch.nn.functional.binary_cross_entropy_with_logits(output.squeeze(), target.float())


class Loss:
  """Available loss functions.  Usage: ``Loss.CrossEntropy()``."""
  CrossEntropy = _CrossEntropy
  MSE = _MSE
  BCEWithLogits = _BCEWithLogits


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
  """Training configuration for a federated task.

  ``inputs`` is a list of :class:`Field` descriptors (accessed on the class).
  ``target`` is a single :class:`Field` descriptor.
  """

  def __init__(
    self,
    inputs: list,
    target: Any,
    loss: _LossBase,
    optimizer: _OptimizerBase,
    local_epochs: int = 1,
    batch_size: int = 32,
  ):
    for i, f in enumerate(inputs):
      if not isinstance(f, Field):
        raise TypeError(f"inputs[{i}]: expected a field() descriptor, got {type(f).__name__}. Use RecordClass.field_name")
    if not isinstance(target, Field):
      raise TypeError(f"target: expected a field() descriptor, got {type(target).__name__}. Use RecordClass.field_name")
    # Validate no duplicate fields in inputs
    seen = set()
    for f in inputs:
      key = (f.owner.__name__, f.name)
      if key in seen:
        raise ValueError(f"Duplicate field in inputs: {f.owner.__name__}.{f.name}")
      seen.add(key)
    # Validate record class names follow <Name>Record convention
    all_fields = list(inputs) + [target]
    for f in all_fields:
      cls_name = f.owner.__name__
      ds_name = cls_name.removesuffix("Record")
      if not ds_name:
        raise ValueError(f"Record class cannot be named just 'Record'. Use <DatasetName>Record (e.g. IrisRecord)")
    # Validate all fields come from the same record class (multi-dataset not yet supported)
    owner_names = {f.owner.__name__ for f in all_fields}
    if len(owner_names) > 1:
      raise ValueError(
        f"All inputs and target must come from the same record class, "
        f"but found fields from: {', '.join(sorted(owner_names))}. "
        f"Multi-dataset training is not yet supported."
      )
    self.inputs = inputs
    self.target = target
    self.loss = loss
    self.optimizer = optimizer
    self.local_epochs = local_epochs
    self.batch_size = batch_size

  def _to_json(self) -> dict:
    """Serialize to the JSON format expected by the native training CLI."""
    input_fields = []
    for f in self.inputs:
      input_fields.append(_field_to_json(f))

    target_field = _field_to_json(self.target)

    # Group fields by dataset (owner class)
    datasets: dict[str, dict] = {}
    all_fields = list(self.inputs) + [self.target]
    for f in all_fields:
      ds_name = f.owner.__name__.removesuffix("Record")
      if ds_name not in datasets:
        datasets[ds_name] = {"input": [], "target": None}

    for f in self.inputs:
      ds_name = f.owner.__name__.removesuffix("Record")
      datasets[ds_name]["input"].append(_field_to_json(f))

    ds_name = self.target.owner.__name__.removesuffix("Record")
    datasets[ds_name]["target"] = target_field

    return {
      "optimizer": self.optimizer._to_json(),
      "loss": self.loss._key,
      "local_epochs": self.local_epochs,
      "batch_size": self.batch_size,
      "datasets": datasets,
    }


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
  if f.shape:
    result["dims"] = f.shape
  return result


# ---------------------------------------------------------------------------
# Record → safetensors conversion
# ---------------------------------------------------------------------------

def _records_to_safetensors(records: list, path: str) -> None:
  """Convert a list of record dataclass instances to a safetensors file."""
  if not records:
    raise ValueError("Dataset must contain at least one record")

  record_cls = type(records[0])
  columns: dict[str, list] = {}
  for f in dc_fields(record_cls):
    columns[f.name] = []

  for rec in records:
    for f in dc_fields(record_cls):
      columns[f.name].append(getattr(rec, f.name))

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
# Native training CLI discovery
# ---------------------------------------------------------------------------

_train_cli = None


def _find_train_cli() -> str:
  machine = platform.machine()
  if sys.platform == "darwin" and machine in ("arm64", "aarch64"):
    plat = "osx-aarch64"
  elif sys.platform == "linux" and machine in ("x86_64", "amd64"):
    plat = "linux-x86_64"
  elif sys.platform == "linux" and machine == "aarch64":
    plat = "linux-aarch64"
  else:
    raise RuntimeError(f"Unsupported platform: {sys.platform}-{machine}")

  cli_name = f"pytorch_train-{plat}"

  env_path = os.environ.get("IFED_BRIDGE_PATH")
  if env_path:
    candidate = os.path.join(env_path, cli_name)
    if os.path.isfile(candidate):
      return candidate
    raise RuntimeError(f"IFED_BRIDGE_PATH set but {cli_name} not found in: {env_path}")

  ifed_home = os.path.join(os.path.expanduser("~"), ".ifed", "pytorch", "native-libs")
  candidate = os.path.join(ifed_home, cli_name)
  if os.path.isfile(candidate):
    return candidate

  d = os.path.abspath(os.getcwd())
  for _ in range(10):
    candidate = os.path.join(d, "engine", "pytorch", "agent", "build", "native-libs", cli_name)
    if os.path.isfile(candidate):
      return candidate
    parent = os.path.dirname(d)
    if parent == d:
      break
    d = parent

  raise RuntimeError(
    f"Training CLI {cli_name} not found. Searched:\n"
    f"  - $IFED_BRIDGE_PATH\n"
    f"  - {ifed_home}\n"
    f"  - <project>/engine/pytorch/agent/build/native-libs/\n"
    f"Set IFED_BRIDGE_PATH to the directory containing the binary."
  )


def _get_train_cli() -> str:
  global _train_cli
  if _train_cli is None:
    _train_cli = _find_train_cli()
  return _train_cli


# ---------------------------------------------------------------------------
# federate() — local training via native CLI
# ---------------------------------------------------------------------------

def federate(model_class: type, agent_state: Any, config: FederateConfig, dataset: list) -> Any:
  """Run one round of local training.

  Args:
    model_class: an ``nn.Module`` subclass (will be TorchScript-compiled).
    agent_state: dict of ``str -> Tensor`` (model weights from server).
    config: a :class:`FederateConfig` describing the training loop.
    dataset: list of record dataclass instances.

  Returns:
    Updated agent state as a ``dict[str, Tensor]``.
  """
  cli = _get_train_cli()
  with tempfile.TemporaryDirectory() as tmp:
    model_path = os.path.join(tmp, "model.pt")
    torch.jit.save(torch.jit.script(model_class()), model_path)

    input_path = os.path.join(tmp, "input.safetensors")
    save_file(agent_state, input_path)

    dataset_path = os.path.join(tmp, "dataset.safetensors")
    _records_to_safetensors(dataset, dataset_path)

    config_path = os.path.join(tmp, "config.json")
    with open(config_path, "w") as f:
      json.dump(config._to_json(), f, indent=2)

    output_path = os.path.join(tmp, "output.safetensors")
    result = subprocess.run(
      [cli, model_path, config_path, input_path, dataset_path, output_path],
      capture_output=True, text=True,
    )
    if result.returncode != 0:
      raise RuntimeError(f"Training failed: {result.stderr.strip()}")

    return load_file(output_path)
