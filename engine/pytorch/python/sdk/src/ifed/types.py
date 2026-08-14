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

  Example::

    class MyData(Dataset):
      age = Integer()
      small_id = Integer(bits=32)
      token_ids = Integer(64)
  """
  def __init__(self, *shape: int, bits: int = 64, tags: list[str] | None = None):
    if bits not in (8, 16, 32, 64):
      raise ValueError(f"Integer bits must be 8, 16, 32, or 64, got {bits}")
    super().__init__(f"int{bits}", shape=shape, bits=bits, tags=tags)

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

    view = _viewgen.build(name, [(f.name, f.dtype) for f in fields])
    view.schema = fields
    view._ifed_dataset = True
    return view


class Dataset(metaclass=_DatasetMeta):
  """Base class for dataset schema declarations.

  Declare fields using descriptors — ``Integer()``, ``Float()``, ``Boolean()``, ``String()``.
  The schema serves as a contract: agents must provide datasets with at least these fields.

  In ``source()``, numeric/boolean fields return ``TensorColumn`` (call ``.tensor()`` for raw Tensor),
  string fields return ``StringColumn``.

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
