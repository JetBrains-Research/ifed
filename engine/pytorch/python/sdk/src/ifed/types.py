from typing import Any, NamedTuple

import torch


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
