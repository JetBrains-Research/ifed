# Datasets

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Datasets

A dataset is declared by subclassing `ifed.Dataset` and listing its fields with **column descriptors** — `Float()`, `Integer()`, `Boolean()`, `String()`, `Categorical()`. The schema is a contract: agents must provide datasets with at least these fields. Inside `source()` you read those fields as typed columns.

## Declaring a dataset

```python
from ifed import Dataset, Float, Integer, String, Boolean, Categorical

class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()
```

The dataset name in `task.yaml` and `simulation.yaml` is the class name verbatim (`Iris`). It must be **PascalCase**.

## Field descriptors

| Descriptor | Tensor dtype | Shape per record | Notes |
|---|---|---|---|
| `Float()` | `float32` | scalar | `Float(bits=16/32/64)` for half/double. |
| `Float(N)` | `float32` | `[N]` vector | `Float(3, 32, 32)` for a 3×32×32 tensor per record. |
| `Integer()` | `int64` | scalar | `Integer(bits=8/16/32/64)`; `Integer(N)` for a vector. |
| `Boolean()` | `bool` | scalar | `Boolean(N)` for a vector. |
| `Categorical()` | `int64` | scalar | Integer category indices for embedding lookup; `Categorical(N)` for a sequence. |
| `String()` | (string column) | variable-length UTF-8 | Read via `StringColumn` methods in `source()`. |

`Dataset.from_rows()` and `Dataset.from_columns()` use these declared dtypes and shapes when materialized for local execution or scoring. For example, `Float(bits=64)` preserves Python double precision, and `Integer(bits=8)` accepts values from -128 to 127. Integer fields require integer values; Boolean fields require booleans. Mismatched shapes and numeric overflow raise an error naming the dataset and field. Existing tensor inputs cannot recover precision already lost before they reach the SDK.

All descriptors accept `tags=[...]` — arbitrary string labels you can use to group columns programmatically:

```python
class Telemetry(Dataset):
  speed = Float(tags=["feature"])
  latency = Float(tags=["feature"])
  language = String(tags=["categorical"])
  clicked = Boolean(tags=["target"])
```

Tags pay off when you **group** columns by role instead of hard-coding their names. Read `schema` (see below) to collect every column carrying a tag, then drive `source()` from that group — adding a new `feature`-tagged column then needs no other code change:

```python
class Model(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=32)
    # Group columns by tag once, at construction time.
    self.feature_names = [f.name for f in Telemetry.schema if "feature" in f.tags]
    self.fc = nn.Linear(len(self.feature_names), 1)

  def source(self, raw: Telemetry) -> Dict[str, torch.Tensor]:
    # Select the whole "feature" group in one call, stacked as [N, K].
    features = raw.floats().select(self.feature_names).tensors()
    return {"features": features, "target": raw.clicked.tensor().float()}
```

`select([...])` takes the tag-derived name list and returns just those columns, keeping every row aligned. The same list reused in `__init__` sizes the model layers. It also works with literal names — pick a subset and reorder in one call:

```python
# Telemetry has speed, latency, language, clicked.
raw.floats().select(["latency", "speed"]).tensors()  # -> [N, 2], columns in this order
```

### The `schema` attribute

Each `Dataset` subclass exposes `schema`, the list of field descriptors. This is handy in `__init__` when you need to build layers from the data shape or pick columns by tag:

```python
float_names = [f.name for f in Telemetry.schema if "float" in f.dtype]
cat_columns = [f.name for f in Telemetry.schema if "categorical" in f.tags]
```

## Reading fields in `source()`

`source()` receives the dataset as a typed object. There are two equivalent ways to read a column:

```python
def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
  # 1. attribute sugar — the compiler rewrites iris.sepal_length to the right accessor
  sl = iris.sepal_length.tensor()
  # 2. explicit accessor (useful for dynamic names)
  sw = iris.get_float("sepal_width").tensor()
  return {"features": torch.stack([sl, sw], dim=1), "label": iris.species.tensor()}
```

Field access returns a **column object**, not a tensor — call `.tensor()` (singular columns) or `.tensors()` (plural/grouped columns) to get the tensor.

### Per-field accessors

| Accessor | Returns |
|---|---|
| `data.<field>` / `data.get_float(name)` | `FloatColumn` |
| `data.get_integer(name)` | `IntegerColumn` |
| `data.get_boolean(name)` | `BooleanColumn` |
| `data.get_categorical(name)` | `CategoricalColumn` |
| `data.get_string(name)` | `StringColumn` |

### Grouped accessors

Operate on every column of a kind at once (sorted by name):

| Accessor | Returns | `.tensors()` shape |
|---|---|---|
| `data.floats()` | `FloatColumns` | `[N, K]` float |
| `data.integers()` | `IntegerColumns` | `[N, K]` (cast to float) |
| `data.booleans()` | `BooleanColumns` | `[N, K]` bool |
| `data.categoricals()` | `CategoricalColumns` | `[N, K]` int64 |
| `data.strings()` | `StringColumns` | (string ops) |

Grouped columns support `.names()`, `.get(name)`, `.select([names])`, `.filter(mask)`, and `.is_null()`.

### Column methods

Singular numeric columns (`FloatColumn`, `IntegerColumn`, …) expose:

- `.tensor()` — the raw 1-D tensor; `.len()` — row count; `.name()`.
- `.is_null()` — bool mask of missing values.
- `FloatColumn.percentile(q)`, `.iqr()`, `.min()`, `.max()` — robust statistics (ignore NaN/Inf/null).
- `FloatColumn.robust_scale(median, factor, clip_radius)` — robust-scale + smooth-clip (NaN/null → 0).
- `IntegerColumn.to_float()`, `BooleanColumn.to_signed()` (True→1, False→−1, null→0).

`StringColumn` exposes `.eq()`, `.contains()`, `.starts_with()`, `.match(regex)`, `.unique(min_count)`, `.hash()`, `.to_categorical(vocab)` (encodes to indices: 0=UNK, 1=NULL, 2+=known), and `.tokenize(tok, add_special_tokens=True)` — tokenize the text with an `ifed.Tokenizer`, returning `(input_ids, attention_mask)`, both `[N, max_len]` int64. See [SDK reference: Tokenizer](sdk-reference.md#tokenizer).

### Dataset-level operations

The dataset object itself supports row-wise reshaping that keeps all columns aligned:

- `data.tensors()` — all non-string fields as `Dict[str, Tensor]` (a quick passthrough in `source()`).
- `data.filter(mask)` — keep rows where `mask` is true; returns a new dataset.
- `data.select([names])` — subset of columns.
- `data.join(other, on, how)` / `data.join_on(other, left_on, right_on, how)` — join two datasets on a key (`inner`/`left`/`right`/`outer`).
- `data.len()`, `data.show()`.

A full preprocessing example:

```python
def source(self, raw: Telemetry) -> Dict[str, torch.Tensor]:
  valid = ~raw.get_boolean("clicked").is_null()
  speed = raw.get_float("speed")
  scaled = speed.robust_scale(speed.percentile(50.0), 1.0 / speed.iqr(), 3.0).tensor()
  lang = raw.get_string("language").to_categorical(["Python", "Java", "Go"]).tensor()
  return {
    "speed": scaled[valid],
    "lang": lang[valid],
    "target": raw.get_boolean("clicked").tensor().float()[valid],
  }
```

See [transforming data in `source()`](virtual-datasets.md) for filtering, joins, and building auxiliary tensors.

## Schema and version matching

Schema is `(field name → dtype)`. When `task.yaml` does not pin `version` for a dataset, all stored versions whose schema is a superset of the plan's schema are concatenated. See [task.yaml: automatic version resolution](../task-yaml.md#automatic-version-resolution) for the canonical rules.

## Test data for play mode

When you smoke-test a plan with `ifed task play`, you supply records as plain dicts keyed by field name (one dict per record), grouped per agent:

```python
if __name__ == "__main__":
  from ifed.player import play

  def random_iris(n: int) -> list[dict]:
    return [
      {
        "sepal_length": torch.randn(1).squeeze(),
        "sepal_width": torch.randn(1).squeeze(),
        "petal_length": torch.randn(1).squeeze(),
        "petal_width": torch.randn(1).squeeze(),
        "species": torch.randint(0, 3, (1,)).squeeze(),
      }
      for _ in range(n)
    ]

  play(agents=[{"Iris": random_iris(30)}, {"Iris": random_iris(20)}])
```

There is no auto-generated `Record` class — values are plain Python scalars or tensors per field. See [server callbacks](server-callbacks.md#play-mode).

## Pushing data into datasets

For real agents (not simulation), data is pushed into the typed datastore via the **JVM** agent SDK — there is no Python push API. PyTorch plans consume datasets that a JVM-based agent process has populated separately. See [agent SDK](../../dev/agent-sdk.md). For simulation, see [data sources](../data-sources.md).

## See also

- [Model](model.md) — how `source()` consumes datasets and feeds `forward()`/`loss()`.
- [Transforming data in `source()`](virtual-datasets.md) — filtering, joins, scaling, auxiliary tensors.
- [task.yaml](../task-yaml.md) — declaring `datasets:` requirements.
- [Data sources](../data-sources.md) — populating datasets in simulation.
- [Agent SDK](../../dev/agent-sdk.md) — pushing data into datasets from a real agent.
