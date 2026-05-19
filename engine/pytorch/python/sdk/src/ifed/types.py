from typing import Any, NamedTuple

import torch


class Field:
  """Descriptor for Dataset fields. Use the ``field()`` factory."""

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
  """Create a record field descriptor."""
  return Field(dtype=dtype, size=size)


def state(dtype: type = int) -> Any:
  """Create a builder state descriptor (not a data field)."""
  return State(dtype=dtype)


class _DatasetMeta(type):
  """Auto-generates a ``.Record`` NamedTuple on Dataset subclasses."""
  def __new__(mcs, name, bases, namespace):
    cls = super().__new__(mcs, name, bases, namespace)
    if name == "Dataset" and not any(isinstance(b, _DatasetMeta) for b in bases):
      return cls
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

  @classmethod
  def _get_states(cls) -> list[State]:
    result = []
    for name in vars(cls):
      val = getattr(cls, name)
      if isinstance(val, State):
        result.append(val)
    return result
