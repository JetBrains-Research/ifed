# Datasets and fields

[PyTorch](../README.md) / [Reference](../sdk-reference.md) / Datasets and fields

## Datasets

See the [data guide](../datasets.md) for a complete workflow. Snippets below show individual operations within a source or script.

### `Dataset`

Base class for a dataset schema. Declare fields as class attributes with [field descriptors](#field-descriptors).

```python
class Iris(Dataset):
  sepal_length = Float()
  species = Integer()
```

**`Dataset.schema`** — list of [field-descriptor objects](#descriptor-objects), one per declared column. Read it (usually in `__init__`) to drive code from tags/dtypes instead of hard-coding column names.

```python
feature_names = [f.name for f in Telemetry.schema if "feature" in f.tags]
```

#### Naming the data a script runs on

Four constructors on every `Dataset` subclass build the entries a datastore takes, so the dataset
is named by its class instead of a string that has to match one. Rows are checked against the
declared fields as they are handed over.

| Constructor | Returns | Use |
|---|---|---|
| `Iris.from_parquet(path, transform=None)` | `ParquetDataset` | one local agent's parquet file; `transform` rewrites the loaded `pyarrow.Table` |
| `Iris.from_rows([{field: value}, ...])` | `BuiltInDataset` | rows written in the script, no file on disk |
| `Iris.from_columns(field=[...], ...)` | `BuiltInDataset` | the same rows a column at a time; every column carries one value per record |
| `Iris.from_federation(min_count=1, slice=None, version=None, name=None)` | `FederatedDataset` | what a real agent must hold; `name` is the registered dataset name when it differs from the class, which then becomes its alias |

For `from_rows` and `from_columns`, values are validated and materialized using the declared field dtype and shape. Nested lists represent shaped fields. Integer fields require integers, boolean fields require booleans, and numeric overflow or mismatched shapes fail with the field name. Tensors cannot recover precision already lost before being passed in.

`from_columns` keeps columns intact rather than creating a dictionary per row. Both constructors retain their inputs until local execution or scoring materializes independent tensors; changes to the inputs before materialization are visible to that run.

```python
store = ifed.LocalDatastore(datasets=[Iris.from_parquet("iris.parquet")] * 2)
store = ifed.LocalDatastore(datasets=[Iris.from_rows(rows), Iris.from_rows(rows)])
store = ifed.FederatedDatastore(server="https://ifed.example.org", population="/hive", cardinality=2,
                                datasets=[Iris.from_federation(min_count=100)])
```

One entry per agent: a `LocalDatastore` has no cardinality, so two entries of a dataset are two
agents. `submit()` and `session()` compare the datastore against the datasets a `build_train`
plan reads and fail before compiling anything.

Direct descriptors are also exported: `BuiltInDataset(name, rows)`, `BuiltInDataset(name, columns=...)` and `ParquetDataset(name, path, transform=None)`. Typed `Iris.from_*` constructors carry the schema for validation and are preferred. A parquet transform takes a `pyarrow.Table` and returns a table; it applies only to the local data being loaded.

> In the signatures below, `self` is the `Dataset` instance — i.e. the `raw` parameter your `source(self, raw: Iris)` receives. Examples call them on `raw`.

**`len(self) -> int`** — number of rows.

```python
n = raw.len()
```

**`tensors(self) -> Dict[str, torch.Tensor]`** — all non-string fields as a dict, keyed by column name (quick `source()` passthrough).

```python
def source(self, raw: Iris) -> Dict[str, torch.Tensor]:
  return raw.tensors()
```

**`filter(self, mask: torch.Tensor) -> Dataset`** — keep only the rows where `mask` is true; every column stays aligned to the surviving rows.

- `mask` — a 1-D boolean tensor of shape `[N]`, one entry per row in row order, with the same `N` as `raw.len()`.

Build the mask from column comparisons and combine with boolean operators:

- from a value: `col.tensor() > 0`
- from null state: `~col.is_null()`
- from a string: `str_col.eq("x")`, `str_col.contains("err")`
- combine: `&` (and), `|` (or), `~` (not)

```python
score = raw.get_float("score").tensor()                  # [N] float tensor
mask = (score > 0) & ~raw.get_float("score").is_null()  # [N] bool tensor
valid = raw.filter(mask)                                # rows where mask is True
```

**`select(self, columns: List[str]) -> Dataset`** — keep only the named columns.

- `columns` — the column names to retain.

```python
subset = raw.select(["score", "age", "target"])
```

**`join(self, other: Dataset, on: str, how: str) -> Dataset`** — join on a shared key column.

- `other` — the `Dataset` to join with.
- `on` — the shared key column name (present in both datasets).
- `how` — join type: `"inner"` / `"left"` / `"right"` / `"outer"`.

```python
merged = events.join(labels, "request_id", "inner")
```

**`join_on(self, other: Dataset, left_on: str, right_on: str, how: str) -> Dataset`** — join on differently-named keys.

- `other` — the `Dataset` to join with.
- `left_on` — key column in this dataset.
- `right_on` — key column in `other`.
- `how` — join type: `"inner"` / `"left"` / `"right"` / `"outer"`.

```python
merged = events.join_on(labels, "request_id", "id", "left")
```

Both methods perform **many-to-one** joins. Left keys may repeat; non-null right keys must be unique, even if they would not match a left row. Duplicates fail with `DATASET_JOIN_DUPLICATE_KEY`. Null keys never match, including other nulls. Empty strings and zero are ordinary keys when their null mask is false.

Keys must have compatible types: both strings, both scalar `int64` integers, or both scalar categorical columns. Categorical keys must use the same category encoding. String keys compare their complete contents. Join modes are `inner`, `left`, `right`, and `outer`.

For `join`, the output contains one key column, taking the right key for right-only rows. For `join_on` with different names, both keys remain; a missing side has a null key. Overlapping right column names receive `_right`; if this still conflicts with another output name, the operation fails with `DATASET_JOIN_COLUMN_COLLISION`. Tensor shapes, null masks, and categorical metadata are preserved.

Rows follow left input order for matches and retained left-only rows, followed by retained right-only rows in right input order. For example, joining left keys `[1]` with right keys `[1, 1]` raises a duplicate-key error; an outer join of `[1]` with `[2]` produces keys `[1, 2]`.

Single-column getters — each takes one argument, `name` (`str`), the column name:

| Method | Returns |
|---|---|
| `get_float(self, name: str)` | [`FloatColumn`](columns.md#floatcolumn) |
| `get_integer(self, name: str)` | [`IntegerColumn`](columns.md#integercolumn) |
| `get_boolean(self, name: str)` | [`BooleanColumn`](columns.md#booleancolumn) |
| `get_categorical(self, name: str)` | [`CategoricalColumn`](columns.md#categoricalcolumn) |
| `get_string(self, name: str)` | [`StringColumn`](columns.md#stringcolumn) |

```python
median = raw.get_float("score").percentile(50.0)
```

All-columns-of-a-type getters — none take arguments:

| Method | Returns |
|---|---|
| `floats(self)` | [`FloatColumns`](columns.md#plural-column-types) |
| `integers(self)` | `IntegerColumns` |
| `booleans(self)` | `BooleanColumns` |
| `categoricals(self)` | `CategoricalColumns` |
| `strings(self)` | [`StringColumns`](columns.md#stringcolumns) |

```python
features = raw.floats().tensors()   # [N, K]
```

**`show(self) -> None`** — print the dataset as a pandas-style table (debugging).

---

## Field descriptors

Declare columns inside a `Dataset`. All accept `tags` (user labels for grouping via `schema`). `Float`, `Boolean`, `Integer`, and `Categorical` take a per-record `*shape` (vectors/matrices); `String` is scalar-only (variable-length).

**`Float(*shape: int, bits: int = 32, tags: List[str] | None = None)`** — float column.

- `*shape` — per-record dimensions for vector/matrix columns; omit for a scalar.
- `bits` — float width (`16` / `32` / `64`).
- `tags` — user labels for grouping via `schema`.

```python
score = Float()
embedding = Float(128)            # [N, 128]
speed = Float(tags=["feature"])
```

**`Integer(*shape: int, bits: int = 64, tags: List[str] | None = None)`** — integer column.

- `*shape` — per-record dimensions for vector/matrix columns; omit for a scalar.
- `bits` — integer width (`8` / `16` / `32` / `64`).
- `tags` — user labels for grouping via `schema`.

```python
age = Integer()
token_ids = Integer(64)           # [N, 64]
request_id = Integer(tags=["key"])
```

**`Boolean(*shape: int, tags: List[str] | None = None)`** — boolean column.

- `*shape` — per-record dimensions; omit for a scalar.
- `tags` — user labels for grouping via `schema`.

```python
clicked = Boolean(tags=["target"])
```

**`String(tags: List[str] | None = None)`** — variable-length string column.

- `tags` — user labels for grouping via `schema`.

```python
language = String(tags=["categorical"])
```

**`Categorical(*shape: int, tags: List[str] | None = None)`** — integer category index for embedding lookup (int64).

- `*shape` — per-record dimensions for sequences of category indices; omit for a scalar.
- `tags` — user labels for grouping via `schema`.

```python
group = Categorical()
token_seq = Categorical(32)       # [N, 32]
```

### Descriptor objects

Each entry in `Dataset.schema` is the descriptor object you created above, with its name filled in. These are the attributes you read when introspecting a schema:

| Attribute | Type | Meaning |
|---|---|---|
| `.name` | `str` | Column name (the attribute name in the `Dataset`; set automatically). |
| `.dtype` | `str` | Storage dtype: `"float32"` / `"float16"` / `"float64"`, `"int8"`…`"int64"`, `"bool"`, `"string"`, `"categorical"`. |
| `.shape` | `tuple` | Per-record dimensions — `()` for a scalar, `(128,)` for `Float(128)`, `(3, 32, 32)` for `Float(3, 32, 32)`. |
| `.bits` | `int \| None` | Numeric bit width (e.g. `32`); `None` for `String`/`Boolean`. |
| `.tags` | `List[str]` | The labels you passed via `tags=`. |

```python
class Telemetry(Dataset):
  speed = Float(tags=["feature"])
  language = String(tags=["categorical"])

# Introspect in __init__:
features = [f.name for f in Telemetry.schema if "feature" in f.tags]   # ["speed"]
strings  = [f.name for f in Telemetry.schema if f.dtype == "string"]   # ["language"]
```

---
