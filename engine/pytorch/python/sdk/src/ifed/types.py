import os

import torch


class _FieldDescriptor:
  def __init__(self, dtype: str, shape: tuple = (), bits: int | None = None, tags: list[str] | None = None):
    self.dtype = dtype
    self.shape = shape
    self.bits = bits
    self.tags = tags or []
    self.name = ""

class Integer(_FieldDescriptor):
  """Integer field descriptor. Stored as int8/int16/int32/int64. Optional shape for vectors/matrices.

  Args:
    *shape: Dimensions per record. No args = scalar. ``Integer(128)`` = vector of 128.
    bits: 8, 16, 32, or 64 (default 64).
    signed: False selects uint8 and requires bits=8.

  Example::

    class MyData(Dataset):
      age = Integer()
      small_id = Integer(bits=32)
      token_ids = Integer(64)
  """
  def __init__(self, *shape: int, bits: int = 64, signed: bool = True, tags: list[str] | None = None):
    if bits not in (8, 16, 32, 64):
      raise ValueError(f"Integer bits must be 8, 16, 32, or 64, got {bits}")
    if not signed and bits != 8:
      raise ValueError("Only unsigned 8-bit tensors are supported; use signed int32/int64 for widened values")
    super().__init__(f"{'int' if signed else 'uint'}{bits}", shape=shape, bits=bits, tags=tags)

class Float(_FieldDescriptor):
  """Float field descriptor. Stored as float32. Optional shape for vectors/matrices.

  Args:
    *shape: Dimensions per record. No args = scalar. ``Float(128)`` = vector of 128.
      ``Float(3, 32, 32)`` = 3x32x32 matrix per record.

  Example::

    class MyData(Dataset):
      score = Float()
      embedding = Float(128)
      image = Float(3, 32, 32)
  """
  def __init__(self, *shape: int, bits: int = 32, tags: list[str] | None = None):
    if bits not in (16, 32, 64):
      raise ValueError(f"Float bits must be 16, 32, or 64, got {bits}")
    super().__init__(f"float{bits}", shape=shape, bits=bits, tags=tags)

class Boolean(_FieldDescriptor):
  """Boolean field descriptor. Optional shape for vectors.

  Args:
    *shape: Dimensions per record. No args = scalar.

  Example::

    class MyData(Dataset):
      active = Boolean()
      flags = Boolean(32)
  """
  def __init__(self, *shape: int, tags: list[str] | None = None):
    super().__init__("bool", shape=shape, tags=tags)

class String(_FieldDescriptor):
  """String field descriptor. Variable-length UTF-8 strings.

  In ``source()``, accessing a String field returns a ``StringColumn``
  with methods like ``to_categorical()``, ``eq()``, ``contains()``, etc.

  Example::

    class MyData(Dataset):
      name = String()

    def source(self, data: MyData) -> Dict[str, Tensor]:
      cat = data.name.to_categorical(["cat", "dog"]).tensor()
      return {"cat": cat}
  """
  def __init__(self, tags: list[str] | None = None):
    super().__init__("string", tags=tags)

class Categorical(_FieldDescriptor):
  """Categorical field descriptor. Stored as int64. Optional shape for sequences of category indices.

  Args:
    *shape: Dimensions per record. No args = scalar. ``Categorical(32)`` = sequence of 32 indices.

  Example::

    class MyData(Dataset):
      group = Categorical()
      token_seq = Categorical(32)
  """
  def __init__(self, *shape: int, tags: list[str] | None = None):
    super().__init__("categorical", shape=shape, bits=64, tags=tags)


def _from_rows(cls, rows: list):
  """One agent's rows, written in the script: ``Iris.from_rows([{"sepal_length": 5.1, ...}])``."""
  from ifed.task import BuiltInDataset

  return BuiltInDataset(cls.__name__, rows, schema=tuple(cls.schema))


def _from_columns(cls, **columns):
  """The same rows, a column at a time: ``Iris.from_rows`` without the dict per record.

  ``Reviews.from_columns(text=["good", "bad"], label=[1, 0])`` -- one value per record in each
  column, or a tensor whose first dimension is the records.
  """
  from ifed.task import BuiltInDataset

  return BuiltInDataset(cls.__name__, columns=columns, schema=tuple(cls.schema))


def _from_parquet(cls, path, transform=None):
  """One agent's rows, as a parquet file on this machine: ``Iris.from_parquet("iris.parquet")``."""
  from ifed.task import ParquetDataset

  return ParquetDataset(cls.__name__, os.fspath(path), transform)


def _from_federation(cls, *, min_count: int = 1, slice=None, version=None, name=None):
  """What a real agent must hold: ``Iris.from_federation(min_count=100)``.

  ``name`` is the dataset name the agents registered, for a physical dataset that goes by
  something other than the declared class; this class is then its alias.
  """
  from ifed.task import FederatedDataset

  if name is None:
    return FederatedDataset(cls.__name__, min_count=min_count, slice=slice, version=version)
  return FederatedDataset(
    name, min_count=min_count, slice=slice, version=version, alias=cls.__name__
  )


# Attached to every Dataset subclass, so the datastore names its datasets by class and not by
# a string that has to match one. Classmethods: TorchScript compiles neither.
_HELPERS = {
  "from_rows": _from_rows,
  "from_columns": _from_columns,
  "from_parquet": _from_parquet,
  "from_federation": _from_federation,
}


class _DatasetMeta(type):
  def __new__(mcs, name, bases, namespace):
    fields = []
    for attr_name, value in namespace.items():
      if isinstance(value, _FieldDescriptor):
        value.name = attr_name
        fields.append(value)

    if namespace.get("_ifed_dataset_base"):
      cls = super().__new__(mcs, name, bases, namespace)
      cls.schema = fields
      return cls

    if not any(getattr(b, "_ifed_dataset_base", False) for b in bases):
      raise TypeError(
        f"'{name}' uses the Dataset metaclass without inheriting ifed.Dataset. "
        f"Declare it as `class {name}(ifed.Dataset)`."
      )

    from ifed import _viewgen

    view = _viewgen.build(name, fields)
    if vars(view).get("_ifed_dataset") is True:
      return view
    view.schema = fields
    view._ifed_dataset = True
    # after the build: the generated view has its own namespace, and this one is not scripted
    for attr, helper in _HELPERS.items():
      setattr(view, attr, classmethod(helper))
    return view


class Dataset(metaclass=_DatasetMeta):
  """Base class for dataset schema declarations.

  Declare fields using descriptors — ``Integer()``, ``Float()``, ``Boolean()``, ``String()``.
  The schema serves as a contract: agents must provide datasets with at least these fields.

  In ``source()``, numeric/boolean fields return ``TensorColumn`` (call ``.tensor()`` for raw Tensor),
  string fields return ``StringColumn``.

  Constructors, for the datastore a script runs on: ``Iris.from_parquet(path)``,
  ``Iris.from_rows(rows)``, ``Iris.from_columns(field=[...])``, ``Iris.from_federation()``.

  Methods available in ``source()`` (via C++ engine):
    - ``data.field_name`` — access a field (TensorColumn or StringColumn)
    - ``data.tensors()`` — all non-string fields as ``Dict[str, Tensor]``
    - ``data.filter(mask)`` — filter all columns by bool mask, returns a new Dataset
    - ``data.show()`` — print dataset contents (pandas-style table)
    - ``data.len()`` — number of rows

  Example::

    class Iris(Dataset):
      sepal_length = Float()
      species = String()

    class Model(FederatedModel):
      def source(self, iris: Iris) -> Dict[str, Tensor]:
        label = iris.species.to_categorical(["setosa", "versicolor", "virginica"]).tensor()
        return {"features": iris.sepal_length.tensor(), "label": label}
  """
  _ifed_dataset_base = True
