import os
from typing import Any, Callable, Dict, List, Optional, Tuple, TypeVar, Union

import torch

from ifed.task import BuiltInDataset, FederatedDataset, ParquetDataset

# Row-preserving Dataset methods return the caller's own subclass, so chained
# calls keep the declared field surface (typing.Self needs 3.11; floor is 3.10).
_D = TypeVar("_D", bound="Dataset")


class Tokenizer:
  """HF tokenizer baked into model.pt; native scriptable custom class."""
  @classmethod
  def from_file(cls, path: str, max_len: int) -> "Tokenizer":
    """Load an HF ``tokenizer.json``. Use in ``__init__``::

      self.tok = ifed.Tokenizer.from_file("tokenizer.json", max_len=128)
    """
    ...
  def vocab_size(self) -> int:
    """Vocabulary size. Use for the embedding table::

      self.emb = nn.Embedding(self.tok.vocab_size(), 16, padding_idx=self.tok.pad_id())
    """
    ...
  def pad_id(self) -> int:
    """[PAD] token id (-1 if absent)."""
    ...
  def token_to_id(self, token: str) -> int:
    """Vocab id of a token (-1 if absent)."""
    ...


class StringColumn:
  """A single column of variable-length strings."""
  def __str__(self) -> str: ...
  def len(self) -> int:
    """Number of strings.

    Example::

      n = raw.get_string("lang").len()  # 1000
    """
    ...
  def get(self, index: int) -> str:
    """String at index.

    Example::

      first = raw.get_string("lang").get(0)  # "Python"
    """
    ...
  def eq(self, value: str) -> torch.Tensor:
    """Bool tensor: True where element equals value.

    Example::

      mask = raw.get_string("lang").eq("Python")
      python_data = raw.filter(mask)
    """
    ...
  def contains(self, substring: str) -> torch.Tensor:
    """Bool tensor: True where element contains substring.

    Example::

      mask = raw.get_string("msg").contains("error")
    """
    ...
  def starts_with(self, prefix: str) -> torch.Tensor:
    """Bool tensor: True where element starts with prefix.

    Example::

      mask = raw.get_string("path").starts_with("/api/")
    """
    ...
  def match(self, pattern: str) -> torch.Tensor:
    """Bool tensor: True where element matches regex pattern.

    Example::

      mask = raw.get_string("email").match(r"@company\\.com$")
    """
    ...
  def unique(self, min_count: int = 1) -> List[str]:
    """Sorted unique non-empty strings. min_count filters by occurrence.

    Example::

      vocab = raw.get_string("lang").unique()        # all unique
      vocab = raw.get_string("lang").unique(10)       # only values appearing 10+ times
    """
    ...
  def hash(self) -> "IntegerColumn":
    """FNV-1a hash of each string as int64; collisions are possible. Join on the original strings.

    Example::

      hashes = raw.get_string("request_id").hash()
    """
    ...
  def to_categorical(self, vocab: List[str]) -> "CategoricalColumn":
    """Encode to categorical indices: 0=UNK, 1=NULL, 2+=known.

    Example::

      cat = raw.get_string("lang").to_categorical(["Python", "Java", "Go"])
      indices = cat.tensor()  # tensor([2, 0, 3, ...])
    """
    ...
  def tokenize(self, tok: Tokenizer, add_special_tokens: bool = True) -> Tuple[torch.Tensor, torch.Tensor]:
    """Tokenize each string via a native Tokenizer; returns ``(input_ids, attention_mask)``.

    Example::

      input_ids, attention_mask = data.text.tokenize(self.tok)  # both [N, max_len] int64
    """
    ...
  def filter(self, mask: torch.Tensor) -> "StringColumn":
    """Filter rows by bool mask.

    Example::

      non_empty = raw.get_string("name").filter(~raw.get_string("name").eq(""))
    """
    ...
  def show(self) -> None:
    """Print column contents to stdout."""
    ...


# --- Singular column types (one named field with shape [N, ...]) ---

class FloatColumn:
  """A single float column with optional null mask."""
  def tensor(self) -> torch.Tensor:
    """Field tensor with original shape [N, ...].

    Example::

      tensor = raw.get_float("score").tensor()  # tensor([1.5, 2.0, ...])
    """
    ...
  def len(self) -> int:
    """Number of rows.

    Example::

      n = raw.get_float("score").len()
    """
    ...
  def is_null(self) -> torch.Tensor:
    """[N] bool row mask: True where the field is null/missing.

    Example::

      mask = raw.get_float("score").is_null()
      valid = raw.filter(~mask)
    """
    ...
  def name(self) -> str:
    """Column name.

    Example::

      col = raw.get_float("score")
      print(col.name())  # "score"
    """
    ...
  def percentile(self, q: float) -> float:
    """q-th percentile (0-100), ignoring NaN/Inf/null.

    Example::

      median = raw.get_float("score").percentile(50.0)
      q95 = raw.get_float("score").percentile(95.0)
    """
    ...
  def iqr(self) -> float:
    """Interquartile range (Q75 - Q25), ignoring NaN/Inf/null.

    Example::

      spread = raw.get_float("score").iqr()
      factor = 1.0 / spread if spread > 0 else 0.0
    """
    ...
  def min(self) -> float:
    """Minimum value, ignoring NaN/Inf/null.

    Example::

      lo = raw.get_float("score").min()
    """
    ...
  def max(self) -> float:
    """Maximum value, ignoring NaN/Inf/null.

    Example::

      hi = raw.get_float("score").max()
    """
    ...
  def robust_scale(self, median: float, factor: float, clip_radius: float) -> "FloatColumn":
    """Robust-scale + smooth-clip. NaN/Inf/null become 0.

    Formula: ``scaled = factor * (x - median); result = scaled / sqrt(1 + (scaled / clip_radius)^2)``

    Example::

      col = raw.get_float("score")
      scaled = col.robust_scale(col.percentile(50.0), 1.0 / col.iqr(), 3.0)
    """
    ...
  def show(self) -> None:
    """Print column contents to stdout (pandas-style)."""
    ...
  def __str__(self) -> str: ...


class IntegerColumn:
  """A single integer column with optional null mask."""
  def tensor(self) -> torch.Tensor:
    """Int64 field tensor with original shape [N, ...].

    Example::

      tensor = raw.get_integer("age").tensor()
    """
    ...
  def len(self) -> int:
    """Number of rows.

    Example::

      n = raw.get_integer("age").len()
    """
    ...
  def is_null(self) -> torch.Tensor:
    """[N] bool row mask: True where null.

    Example::

      valid_age = torch.where(raw.get_integer("age").is_null(), torch.tensor(0), raw.get_integer("age").tensor())
    """
    ...
  def name(self) -> str:
    """Column name."""
    ...
  def to_float(self) -> FloatColumn:
    """Cast to FloatColumn (float32). Enables percentile/iqr/robust_scale.

    Example::

      raw.get_integer("age").to_float().robust_scale(median, factor, 3.0)
    """
    ...
  def show(self) -> None:
    """Print column contents to stdout."""
    ...
  def __str__(self) -> str: ...


class BooleanColumn:
  """A single boolean column with optional null mask."""
  def tensor(self) -> torch.Tensor:
    """Boolean field tensor with original shape [N, ...].

    Example::

      mask = raw.get_boolean("active").tensor()
    """
    ...
  def len(self) -> int:
    """Number of rows."""
    ...
  def is_null(self) -> torch.Tensor:
    """[N] bool row mask: True where null."""
    ...
  def name(self) -> str:
    """Column name."""
    ...
  def to_signed(self) -> IntegerColumn:
    """True->1, False->-1, Null->0.

    Example::

      signed = raw.get_boolean("active").to_signed()
      features = signed.tensor().float()  # tensor([1., -1., 0., ...])
    """
    ...
  def show(self) -> None:
    """Print column contents to stdout."""
    ...
  def __str__(self) -> str: ...


class CategoricalColumn:
  """A single categorical column (int64 indices) with optional null mask."""
  def tensor(self) -> torch.Tensor:
    """Int64 field tensor with original shape [N, ...]. 0=UNK, 1=NULL, 2+=known categories.

    Example::

      indices = raw.get_string("lang").to_categorical(vocab).tensor()
    """
    ...
  def len(self) -> int:
    """Number of rows."""
    ...
  def is_null(self) -> torch.Tensor:
    """[N] bool row mask: True where null."""
    ...
  def name(self) -> str:
    """Column name."""
    ...
  def show(self) -> None:
    """Print column contents to stdout."""
    ...
  def __str__(self) -> str: ...


# --- Plural column types (ordered fields, materialized as [N, K]) ---

class FloatColumns:
  """Float fields retaining their original [N, ...] shapes."""
  def tensors(self) -> torch.Tensor:
    """New float32 matrix [N, K]; K sums the flattened field widths.

    Example::

      all_floats = raw.floats().tensors()  # shape [N, 20]
    """
    ...
  def len(self) -> int:
    """Number of rows.

    Example::

      n = raw.floats().len()
    """
    ...
  def is_null(self) -> torch.Tensor:
    """[N, K] bool mask; row nulls repeat across each field’s components.

    Example::

      null_count = raw.floats().is_null().sum()
    """
    ...
  def names(self) -> List[str]:
    """Field names in collection order; dataset accessors start alphabetically.

    Example::

      for name in raw.floats().names():
        col = raw.get_float(name)
    """
    ...
  def get(self, name: str) -> FloatColumn:
    """Get a complete field with its original shape and [N] row null mask.

    Example::

      score = raw.floats().get("score")
    """
    ...
  def select(self, columns: List[str]) -> "FloatColumns":
    """Select unique field names in the requested order; [] retains N rows.

    Example::

      speeds = raw.floats().select(["speed_1s", "speed_5s", "speed_30s"])
    """
    ...
  def filter(self, mask: torch.Tensor) -> "FloatColumns":
    """Filter rows by bool mask.

    Example::

      valid = raw.floats().filter(~raw.get_boolean("target").is_null())
    """
    ...
  def concat(self, other: "FloatColumns") -> "FloatColumns":
    """Append fields with the same row count; suffix overlaps with _right and reject remaining collisions.

    Example::

      features = raw.floats().concat(raw.integers().to_floats())
    """
    ...
  def show(self) -> None:
    """Print all columns as a pandas-style table."""
    ...
  def __str__(self) -> str: ...


class IntegerColumns:
  """Integer fields (non-categorical) retaining their original shapes."""
  def tensors(self) -> torch.Tensor:
    """New int64 matrix [N, K]; K sums the flattened field widths.

    Example::

      ints = raw.integers().tensors()
    """
    ...
  def len(self) -> int:
    """Number of rows."""
    ...
  def is_null(self) -> torch.Tensor:
    """[N, K] bool mask; row nulls repeat across each field’s components."""
    ...
  def names(self) -> List[str]:
    """Field names in collection order; dataset accessors start alphabetically."""
    ...
  def get(self, name: str) -> IntegerColumn:
    """Get a complete field with its original shape and [N] row null mask.

    Example::

      age = raw.integers().get("age")
    """
    ...
  def select(self, columns: List[str]) -> "IntegerColumns":
    """Select unique field names in the requested order; [] retains N rows."""
    ...
  def filter(self, mask: torch.Tensor) -> "IntegerColumns":
    """Filter rows by bool mask."""
    ...
  def to_floats(self) -> FloatColumns:
    """Cast all columns to FloatColumns (float32).

    Example::

      all_numeric = raw.floats().concat(raw.integers().to_floats())
    """
    ...
  def show(self) -> None:
    """Print all columns as a pandas-style table."""
    ...
  def __str__(self) -> str: ...


class BooleanColumns:
  """Boolean fields retaining their original shapes."""
  def tensors(self) -> torch.Tensor:
    """New bool matrix [N, K]; K sums the flattened field widths."""
    ...
  def len(self) -> int:
    """Number of rows."""
    ...
  def is_null(self) -> torch.Tensor:
    """[N, K] bool mask; row nulls repeat across each field’s components."""
    ...
  def names(self) -> List[str]:
    """Field names in collection order; dataset accessors start alphabetically."""
    ...
  def get(self, name: str) -> BooleanColumn:
    """Get a complete field with its original shape and [N] row null mask."""
    ...
  def select(self, columns: List[str]) -> "BooleanColumns":
    """Select unique field names in the requested order; [] retains N rows."""
    ...
  def filter(self, mask: torch.Tensor) -> "BooleanColumns":
    """Filter rows by bool mask."""
    ...
  def to_signed(self) -> IntegerColumns:
    """True->1, False->-1, Null->0 for all columns.

    Example::

      bv = raw.booleans().to_signed().tensors().float()
    """
    ...
  def show(self) -> None:
    """Print all columns as a pandas-style table."""
    ...
  def __str__(self) -> str: ...


class CategoricalColumns:
  """Categorical fields retaining their original shapes."""
  def tensors(self) -> torch.Tensor:
    """New int64 matrix [N, K]; K sums the flattened field widths."""
    ...
  def len(self) -> int:
    """Number of rows."""
    ...
  def is_null(self) -> torch.Tensor:
    """[N, K] bool mask; row nulls repeat across each field’s components."""
    ...
  def names(self) -> List[str]:
    """Field names in collection order; dataset accessors start alphabetically."""
    ...
  def get(self, name: str) -> CategoricalColumn:
    """Get a complete field with its original shape and [N] row null mask."""
    ...
  def select(self, columns: List[str]) -> "CategoricalColumns":
    """Select unique field names in the requested order; [] retains N rows."""
    ...
  def filter(self, mask: torch.Tensor) -> "CategoricalColumns":
    """Filter rows by bool mask."""
    ...
  def show(self) -> None:
    """Print all columns as a pandas-style table."""
    ...
  def __str__(self) -> str: ...


class StringColumns:
  """Multiple string columns selected by name."""
  def names(self) -> List[str]:
    """Column names.

    Example::

      for name in raw.strings().names():
        print(name)
    """
    ...
  def get(self, name: str) -> StringColumn:
    """Extract single column by name.

    Example::

      lang = raw.strings().get("language")
    """
    ...
  def select(self, columns: List[str]) -> "StringColumns":
    """Subset to named columns.

    Example::

      cat_strings = raw.strings().select(["lang", "editor"])
    """
    ...
  def filter(self, mask: torch.Tensor) -> "StringColumns":
    """Filter rows by bool mask.

    Example::

      valid = raw.strings().filter(~raw.get_boolean("target").is_null())
    """
    ...
  def show(self) -> None:
    """Print all columns as a table."""
    ...
  def __str__(self) -> str: ...


class _FieldDescriptor:
  dtype: str
  shape: tuple
  bits: int | None
  tags: List[str]
  name: str

class Integer(_FieldDescriptor):
  def __init__(self, *shape: int, bits: int = 64, signed: bool = True, tags: List[str] | None = None) -> None:
    """Integer field. bits: 8, 16, 32, or 64. shape: per-record dimensions. tags: user-defined labels.

    Example::

      age = Integer()
      small_id = Integer(bits=32)
      token_ids = Integer(64)
      request_id = Integer(tags=["key"])
    """
    ...
  def __get__(self, obj: object, objtype: type = ...) -> IntegerColumn: ...

class Float(_FieldDescriptor):
  def __init__(self, *shape: int, bits: int = 32, tags: List[str] | None = None) -> None:
    """Float field. bits: 16, 32, or 64. shape: per-record dimensions. tags: user-defined labels.

    Example::

      score = Float()
      embedding = Float(128)
      speed = Float(tags=["feature"])
    """
    ...
  def __get__(self, obj: object, objtype: type = ...) -> FloatColumn: ...

class Boolean(_FieldDescriptor):
  def __init__(self, *shape: int, tags: List[str] | None = None) -> None:
    """Boolean field. tags: user-defined labels.

    Example::

      active = Boolean()
      target = Boolean(tags=["target"])
    """
    ...
  def __get__(self, obj: object, objtype: type = ...) -> BooleanColumn: ...

class String(_FieldDescriptor):
  def __init__(self, tags: List[str] | None = None) -> None:
    """String field. tags: user-defined labels.

    Example::

      name = String()
      language = String(tags=["categorical"])
    """
    ...
  def __get__(self, obj: object, objtype: type = ...) -> StringColumn: ...

class Categorical(_FieldDescriptor):
  def __init__(self, *shape: int, tags: List[str] | None = None) -> None:
    """Categorical integer field for embedding lookup. Stored as int64. shape: per-record dimensions.

    Example::

      group = Categorical()
      token_seq = Categorical(32)
    """
    ...
  def __get__(self, obj: object, objtype: type = ...) -> CategoricalColumn: ...


class Dataset:
  """Base class for dataset schema declarations.

  Example::

    class MyData(Dataset):
      score = Float(tags=["feature"])
      language = String(tags=["categorical"])
      target = Boolean(tags=["target"])
  """
  schema: List[_FieldDescriptor]
  """Field descriptors. Filter by dtype or tags::

    float_names = [f.name for f in MyData.schema if "float" in f.dtype]
    cat_names = [f.name for f in MyData.schema if "categorical" in f.tags]
  """
  @classmethod
  def from_rows(cls, rows: List[Dict[str, Any]]) -> BuiltInDataset:
    """One local agent's rows, written in the script. Checked against the schema here.

    Example::

      rows = [{"sepal_length": 5.1, "species": 0}, ...]
      store = ifed.LocalDatastore(datasets=[Iris.from_rows(rows)] * 2)
    """
    ...
  @classmethod
  def from_columns(cls, **columns: Any) -> BuiltInDataset:
    """The same rows, a column at a time — one value per record in each column.

    Example::

      reviews = Reviews.from_columns(text=["good", "bad"], label=[1, 0])
    """
    ...
  @classmethod
  def from_parquet(
    cls, path: Union[str, os.PathLike], transform: Optional[Callable[[Any], Any]] = None
  ) -> ParquetDataset:
    """One local agent's rows, as a parquet file on this machine.

    ``transform`` rewrites the ``pyarrow.Table`` read off disk before it is materialized.

    Example::

      store = ifed.LocalDatastore(datasets=[Iris.from_parquet("iris.parquet")] * 2)
    """
    ...
  @classmethod
  def from_federation(
    cls,
    *,
    min_count: int = 1,
    slice: Optional[int] = None,
    version: Optional[str] = None,
    name: Optional[str] = None,
  ) -> FederatedDataset:
    """What a real agent must hold for the assigner to pick it.

    ``name`` is the name the agents registered, when the physical dataset goes by something
    other than this class; this class is then its alias.

    Example::

      store = ifed.FederatedDatastore(datasets=[Iris.from_federation(min_count=100)])
    """
    ...
  def tensors(self) -> Dict[str, torch.Tensor]:
    """All non-string fields as Dict[str, Tensor].

    Example::

      return raw.tensors()  # quick passthrough in source()
    """
    ...
  def filter(self: _D, mask: torch.Tensor) -> _D:
    """Filter rows by bool mask.

    Example::

      valid = raw.filter(raw.get_float("score").tensor() > 0)
    """
    ...
  def select(self: _D, columns: List[str]) -> _D:
    """Select columns by name. Returns new Dataset.

    Example::

      subset = raw.select(["score", "age", "target"])
    """
    ...
  def join(self: _D, other: "Dataset", on: str, how: str) -> _D:
    """Many-to-one join on a shared key; right non-null keys must be unique and nulls never match.

    Example::

      merged = raw.join(labels, "request_id", "inner")
    """
    ...
  def join_on(self: _D, other: "Dataset", left_on: str, right_on: str, how: str) -> _D:
    """Many-to-one join retaining both differently-named keys; nulls never match.

    Example::

      merged = raw.join_on(labels, "request_id", "id", "left")
    """
    ...
  def len(self) -> int:
    """Number of rows.

    Example::

      n = raw.len()
    """
    ...
  def get_float(self, name: str) -> FloatColumn:
    """Single float column by name.

    Example::

      score = raw.get_float("score")
      median = score.percentile(50.0)
    """
    ...
  def get_integer(self, name: str) -> IntegerColumn:
    """Single integer column by name.

    Example::

      age = raw.get_integer("age")
    """
    ...
  def get_boolean(self, name: str) -> BooleanColumn:
    """Single boolean column by name.

    Example::

      active = raw.get_boolean("is_active")
    """
    ...
  def get_categorical(self, name: str) -> CategoricalColumn:
    """Single categorical column by name.

    Example::

      group = raw.get_categorical("experiment_group")
    """
    ...
  def get_string(self, name: str) -> StringColumn:
    """Single string column by name.

    Example::

      lang = raw.get_string("language")
      vocab = lang.unique()
    """
    ...
  def strings(self) -> StringColumns:
    """All string columns.

    Example::

      cat = torch.stack([raw.get_string(n).to_categorical(vocabs[n]).tensor() for n in cat_cols], dim=1)
    """
    ...
  def floats(self) -> FloatColumns:
    """All float columns, sorted by name.

    Example::

      for name in raw.floats().names():
        median = raw.get_float(name).percentile(50.0)
    """
    ...
  def integers(self) -> IntegerColumns:
    """All integer columns (non-categorical), sorted by name.

    Example::

      ints = raw.integers().to_floats()  # cast for linear input
    """
    ...
  def categoricals(self) -> CategoricalColumns:
    """All categorical columns, sorted by name.

    Example::

      cat_indices = raw.categoricals().tensors()  # [N, K] int64
    """
    ...
  def booleans(self) -> BooleanColumns:
    """All boolean columns, sorted by name.

    Example::

      bv = raw.booleans().to_signed().tensors().float()
    """
    ...
  def show(self) -> None:
    """Print dataset as a pandas-style table."""
    ...
  def __str__(self) -> str: ...
