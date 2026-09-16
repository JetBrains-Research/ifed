# SDK reference

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / SDK reference

Every public name in the `ifed` package, with a one-line description and a brief example. This is a lookup reference — for the concepts behind each piece, follow the links to the topic pages.

```python
from ifed import (
  Dataset, Float, Integer, Boolean, String, Categorical,
  FederatedModel, Flow, Optimizer, TrainEvaluate, EvalStage, EvalContext,
  Metrics, BinaryMetrics, MulticlassMetrics, RegressionMetrics, MetricsBundle,
  load_params, dump_params,
  aggregate_metrics, classification_metrics, multiclass_metrics, regression_metrics,
  weighted_fedavg,
)
from ifed.player import play, play_agent   # local testing only
```

Contents: [Model](#model) · [Configuration](#configuration) · [Datasets](#datasets) · [Field descriptors](#field-descriptors) · [Columns](#columns) · [Tokenizer](#tokenizer) · [Parameters](#parameter-helpers) · [Metrics](#metrics) · [Server aggregation](#server-side-aggregation) · [Local testing](#local-testing)

Each method lists its parameters one per line, omitting `self`/`cls`. The types are shown in the signature; the bullets explain meaning.

---

## Model

### `FederatedModel`

Base class for every plan's model — subclass it instead of `nn.Module`. The SDK provides only the constructor; you implement the rest. See [model](model.md).

**`__init__(self, flow: Flow.Train | Flow.Evaluate | Flow.Collect, batch_size: int | None = None)`** — register the training config. Call from your subclass's `__init__`.

- `flow` — a `Flow.Train` / `Flow.Evaluate` / `Flow.Collect` instance.
- `batch_size` — batch size, or `None` for the whole `source()` output in one batch.

```python
class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=32)
    self.fc = nn.Linear(4, 3)
```

The methods below are **not** defined by the SDK — you implement them on your subclass. They form the agent-side contract the engine calls:

**`source(self, *datasets: Dataset) -> Dict[str, torch.Tensor]`** — turn raw `Dataset` objects into the training dict. Runs once per round, under `no_grad`, over the agent's full local data. See [transforming data](virtual-datasets.md).

- `*datasets` — the raw `Dataset` instances your plan declares, typed by annotation (e.g. `raw: Iris`); one positional parameter per dataset. Omit entirely for generator-style synthetic data.
- **Returns** — the training batch dict; its keys are yours to choose and are what `forward`/`loss`/`evaluate` index into.

```python
def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
  return {"features": iris.floats().tensors(), "label": iris.species.tensor()}
```

**`forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor`** — forward pass on one batch dict. TorchScript-compiled.

- `data` — one batch as a `Dict[str, torch.Tensor]`, sliced from your `source()` output.

```python
def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.fc(data["features"])
```

**`loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor`** — training loss for one batch. TorchScript-compiled.

- `output` — the tensor returned by `forward()` for this batch.
- `data` — the same batch dict passed to `forward()`.

```python
def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return F.cross_entropy(output, data["label"].long())
```

**`evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None`** — optional; required when `Flow.Train(evaluate=...)` or `Flow.Evaluate()` is set. Runs on the held-out split; feed an accumulator. See [metrics](metrics.md).

- `output` — the tensor returned by `forward()` on the held-out batch.
- `data` — the held-out batch dict.
- `ctx` — an `EvalContext(stage, epoch)`: `ctx.stage` is the `EvalStage` flag for this call (e.g. `AFTER_TRAIN`), `ctx.epoch` the epoch index (or `-1` when not epoch-scoped).

```python
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

**`load(self, state: AgentState) -> None`** — restore weights received from the server at the start of a round.

- `state` — the `AgentState` the server sent for this round (`state.params`, `state.metrics`).

```python
def load(self, state: AgentState) -> None:
  load_params(state.params)
```

**`dump(self) -> AgentState`** — export trained weights (and metrics) back to the server. Must be named `dump`, not `save`.

```python
def dump(self) -> AgentState:
  return AgentState(params=dump_params(), metrics=self.metrics.collect())
```

---

## Configuration

See [federate config](federate-config.md).

### `Flow`

What the agent does each round. Passed as `super().__init__(flow=...)`.

**`Flow.Train(optimizer: Optimizer | None = None, local_epochs: int = 1, shuffle: bool = True, evaluate: TrainEvaluate | None = None)`** — train locally.

- `optimizer` — an `Optimizer.*` instance, or `None` for FedSGD (upload raw gradients).
- `local_epochs` — passes over local data per round (must be `1` for FedSGD).
- `shuffle` — permute train indices each epoch.
- `evaluate` — a `TrainEvaluate`, or `None` to disable evaluation.

```python
Flow.Train(optimizer=Optimizer.Adam(lr=1e-3), local_epochs=3,
           evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2))
```

**`Flow.Evaluate()`** — run `source()` then `evaluate()` only, no training. Requires an `evaluate()` method.

```python
super().__init__(flow=Flow.Evaluate())
```

**`Flow.Collect()`** — run `source()` and `dump()` only (no `forward`/`loss`/`evaluate`). For collecting statistics like per-agent medians or vocabularies.

```python
super().__init__(flow=Flow.Collect())
```

### `Optimizer`

Local optimizers. Optimizer state (momentum, Adam moments) resets every round.

**`Optimizer.Sgd(lr: float = 0.01, momentum: float = 0.0, weight_decay: float = 0.0)`**

- `lr` — learning rate.
- `momentum` — SGD momentum factor.
- `weight_decay` — L2 penalty coefficient.

```python
Optimizer.Sgd(lr=0.01, momentum=0.9)
```

**`Optimizer.Adam(lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.0)`**

- `lr` — learning rate.
- `beta1` — first-moment (mean) decay rate.
- `beta2` — second-moment (variance) decay rate.
- `weight_decay` — L2 penalty coefficient.

```python
Optimizer.Adam(lr=1e-3)
```

**`Optimizer.AdamW(lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.01)`** — Adam with decoupled weight decay.

- `lr` — learning rate.
- `beta1` — first-moment (mean) decay rate.
- `beta2` — second-moment (variance) decay rate.
- `weight_decay` — decoupled weight-decay coefficient.

```python
Optimizer.AdamW(lr=1e-3, weight_decay=0.01)
```

### `TrainEvaluate`

**`TrainEvaluate(stage: EvalStage, dataset_frac: float)`** — turns on in-training evaluation: holds out `dataset_frac` of records and runs `evaluate()` at the chosen `stage`(s). Both fields required.

- `stage` — `EvalStage` flag(s) for when `evaluate()` runs; combine with `|`.
- `dataset_frac` — fraction of local records (0–1) held out for evaluation.

```python
TrainEvaluate(stage=EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN, dataset_frac=0.2)
```

### `EvalStage`

Bitmask of when `evaluate()` runs. Combine with `|`.

| Flag | Value | When |
|---|---|---|
| `EvalStage.NONE` | 0 | No stage prefix (for metrics tracked outside `evaluate()`). |
| `EvalStage.BEFORE_TRAIN` | 1 | Before the first epoch. |
| `EvalStage.AFTER_EPOCH` | 2 | After every epoch. |
| `EvalStage.AFTER_TRAIN` | 4 | After the last epoch. |

```python
stage = EvalStage.AFTER_EPOCH | EvalStage.AFTER_TRAIN
```

### `EvalContext`

**`EvalContext(stage: EvalStage, epoch: int = -1)`** — NamedTuple passed to metric accumulators so they can prefix keys by stage/epoch. `evaluate()` receives one directly as its `ctx` parameter.

- `stage` — the `EvalStage` for the keys being tracked.
- `epoch` — epoch index, or `-1` when not epoch-scoped.

```python
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

---

## Datasets

See [datasets](datasets.md).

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

```python
store = ifed.LocalDatastore(datasets=[Iris.from_parquet("iris.parquet")] * 2)
store = ifed.LocalDatastore(datasets=[Iris.from_rows(rows), Iris.from_rows(rows)])
store = ifed.FederatedDatastore(server="stgn", population="/hive", cardinality=2,
                                datasets=[Iris.from_federation(min_count=100)])
```

One entry per agent: a `LocalDatastore` has no cardinality, so two entries of a dataset are two
agents. `submit()` and `session()` compare the datastore against the datasets a `build_train`
plan reads and fail before compiling anything.

> In the signatures below, `self` is the `Dataset` instance — i.e. the `raw` parameter your `source(self, raw: Iris)` receives. Examples call them on `raw`.

**`len(self) -> int`** — number of rows.

```python
n = raw.len()
```

**`values(self) -> Dict[str, torch.Tensor]`** — all non-string fields as a dict, keyed by column name (quick `source()` passthrough).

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

Single-column getters — each takes one argument, `name` (`str`), the column name:

| Method | Returns |
|---|---|
| `get_float(self, name: str)` | [`FloatColumn`](#floatcolumn) |
| `get_integer(self, name: str)` | [`IntegerColumn`](#integercolumn) |
| `get_boolean(self, name: str)` | [`BooleanColumn`](#booleancolumn) |
| `get_categorical(self, name: str)` | [`CategoricalColumn`](#categoricalcolumn) |
| `get_string(self, name: str)` | [`StringColumn`](#stringcolumn) |

```python
median = raw.get_float("score").percentile(50.0)
```

All-columns-of-a-type getters — none take arguments:

| Method | Returns |
|---|---|
| `floats(self)` | [`FloatColumns`](#plural-column-types) |
| `integers(self)` | `IntegerColumns` |
| `booleans(self)` | `BooleanColumns` |
| `categoricals(self)` | `CategoricalColumns` |
| `strings(self)` | [`StringColumns`](#stringcolumns) |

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

## Columns

Column objects are what you manipulate inside `source()`. Singular types wrap one column (1-D); plural types wrap several stacked as `[N, K]`. In every signature below, `self` is the column object you got from a getter like `raw.get_float("score")` or `raw.floats()`.

### Common single-column methods

`FloatColumn`, `IntegerColumn`, `BooleanColumn`, and `CategoricalColumn` each expose the four methods below with identical behavior. `value` differs by type and is documented per type. (`StringColumn` is different — see its section.)

**`len(self) -> int`** — number of rows.

```python
n = raw.get_float("score").len()
```

**`is_null(self) -> Tensor`** — bool mask, true where the value is null/missing.

```python
valid = raw.filter(~raw.get_float("score").is_null())
```

**`name(self) -> str`** — the column's name.

```python
label = raw.get_float("score").name()   # "score"
```

**`show(self) -> None`** — print the column to stdout (debugging).

```python
raw.get_float("score").show()
```

### `FloatColumn`

**`value(self) -> Tensor`** — the values as a 1-D float tensor.

```python
x = raw.get_float("score").tensor()   # [N]
```

**`percentile(self, q: float) -> float`** — q-th percentile, ignoring NaN/Inf/null.

- `q` — the percentile to compute, in `0`–`100` (e.g. `50.0` for the median).

```python
median = raw.get_float("score").percentile(50.0)
```

**`iqr(self) -> float`** — interquartile range (Q75 − Q25), ignoring NaN/Inf/null.

```python
spread = raw.get_float("score").iqr()
```

**`min(self) -> float`** — minimum value, ignoring NaN/Inf/null.

```python
lo = raw.get_float("score").min()
```

**`max(self) -> float`** — maximum value, ignoring NaN/Inf/null.

```python
hi = raw.get_float("score").max()
```

**`robust_scale(self, median: float, factor: float, clip_radius: float) -> FloatColumn`** — robust-scale + smooth-clip; NaN/Inf/null → 0. `scaled = factor*(x-median)`, `result = scaled / sqrt(1 + (scaled/clip_radius)^2)`.

- `median` — center to subtract (typically `col.percentile(50.0)`).
- `factor` — scale multiplier (typically `1.0 / col.iqr()`).
- `clip_radius` — smooth-clip radius in scaled units.

```python
col = raw.get_float("score")
scaled = col.robust_scale(col.percentile(50.0), 1.0 / col.iqr(), 3.0)
```

### `IntegerColumn`

**`value(self) -> Tensor`** — the values as a 1-D int64 tensor.

```python
ages = raw.get_integer("age").tensor()
```

**`to_float(self) -> FloatColumn`** — cast to a `FloatColumn` (enables `percentile`/`iqr`/`robust_scale`).

```python
raw.get_integer("age").to_float().robust_scale(m, f, 3.0)
```

### `BooleanColumn`

**`value(self) -> Tensor`** — the values as a 1-D bool tensor.

```python
active = raw.get_boolean("active").tensor()
```

**`to_signed(self) -> IntegerColumn`** — map True→1, False→−1, Null→0.

```python
feat = raw.get_boolean("active").to_signed().tensor().float()
```

### `CategoricalColumn`

**`value(self) -> Tensor`** — the indices as a 1-D int64 tensor; `0`=UNK, `1`=NULL, `2+`=known categories.

```python
idx = raw.get_categorical("group").tensor()
```

### `StringColumn`

String columns are not tensors and can't go into the training dict directly. Use them inside `source()` to derive tensors — encode with `to_categorical`, hash with `hash`, or build boolean masks with `eq`/`contains`/`starts_with`/`match` — and return those.

**`len(self) -> int`** — number of rows.

```python
n = raw.get_string("lang").len()
```

**`get(self, i: int) -> str`** — the string at row `i`.

- `i` — the row index.

```python
first = raw.get_string("lang").get(0)
```

**`eq(self, value: str) -> Tensor`** — bool mask, true where the string equals `value`.

- `value` — the string to compare each row against.

```python
mask = raw.get_string("lang").eq("Python")
```

**`contains(self, substring: str) -> Tensor`** — bool mask, true where the string contains `substring`.

- `substring` — the substring to search for.

```python
errs = raw.get_string("msg").contains("error")
```

**`starts_with(self, prefix: str) -> Tensor`** — bool mask, true where the string starts with `prefix`.

- `prefix` — the prefix to test.

```python
api = raw.get_string("path").starts_with("/api/")
```

**`match(self, pattern: str) -> Tensor`** — bool mask, true where the string matches the regex `pattern`.

- `pattern` — the regular expression to match.

```python
corp = raw.get_string("email").match(r"@company\.com$")
```

**`unique(self, min_count: int = 1) -> List[str]`** — distinct non-empty values, returned **sorted lexicographically ascending** (sorted internally — you don't sort the result yourself). Build vocabularies with this; the lexicographic order makes the vocabulary deterministic across agents.

- `min_count` — drop values occurring fewer than this many times.
- **Returns** — the deterministic vocabulary list; pass it straight to `to_categorical`.

```python
vocab = raw.get_string("lang").unique(10)
```

**`hash(self) -> IntegerColumn`** — FNV-1a int64 hash; use for join keys.

```python
key = raw.get_string("request_id").hash()
```

**`to_categorical(self, vocab: List[str]) -> CategoricalColumn`** — encode to indices (`0`=UNK, `1`=NULL, `2+`=vocab).

- `vocab` — the ordered list of known category strings.

```python
cat = raw.get_string("lang").to_categorical(["Python", "Java", "Go"])
```

**`tokenize(self, tok: Tokenizer, add_special_tokens: bool = True) -> Tuple[Tensor, Tensor]`** — tokenize each string with an [`ifed.Tokenizer`](#tokenizer). See [Tokenizer](#tokenizer) for the full contract.

- `tok` — an `ifed.Tokenizer` (loaded in `__init__`).
- `add_special_tokens` — `True` (default) applies the tokenizer.json post-processor (e.g. adds `[CLS]`/`[SEP]`); `False` omits them.
- **Returns** — `(input_ids, attention_mask)`, both `[N, max_len]` int64. `input_ids` is pad-filled with `tok.pad_id()`; `attention_mask` is `1` for real tokens, `0` for padding. Sequences longer than `max_len` are right-truncated.

```python
input_ids, attention_mask = raw.get_string("text").tokenize(self.tok)
```

**`filter(self, mask: torch.Tensor) -> StringColumn`** — keep the rows where `mask` is true.

- `mask` — a 1-D boolean tensor selecting the rows to keep.

```python
errs = raw.get_string("msg")
errs = errs.filter(errs.contains("error"))
```

**`show(self) -> None`** — print the column to stdout (debugging).

```python
raw.get_string("lang").show()
```

### Plural column types

`FloatColumns`, `IntegerColumns`, `BooleanColumns`, `CategoricalColumns` — multiple same-type columns stacked as `[N, K]`. Shared methods (`self` is the plural column object):

**`values(self) -> Tensor`** — `[N, K]` stacked tensor (the common way to build a feature matrix).

```python
features = raw.floats().tensors()   # [N, K]
```

**`names(self) -> List[str]`** — the column names (alphabetical).

```python
cols = raw.floats().names()
```

**`len(self) -> int`** — number of rows.

```python
n = raw.floats().len()
```

**`is_null(self) -> Tensor`** — `[N, K]` bool mask, true where each value is null/missing.

```python
missing = raw.floats().is_null()
```

**`show(self) -> None`** — print the columns to stdout (debugging).

```python
raw.floats().show()
```

**`get(self, name: str) -> <single column>`** — extract one column by name.

- `name` — the column name to extract.

```python
score = raw.floats().get("score")
```

**`select(self, names: List[str]) -> <same plural type>`** — subset to the named columns, **in the given order**.

- `names` — the column names to keep, in the desired output order.

```python
raw.floats().select(["latency", "speed"]).tensors()   # [N, 2]
```

**`filter(self, mask: torch.Tensor) -> <same plural type>`** — keep rows where `mask` is true.

- `mask` — a 1-D boolean tensor selecting the rows to keep.

```python
raw.floats().filter(~raw.get_boolean("target").is_null())
```

Type-specific:

**`concat(self, other: FloatColumns) -> FloatColumns`** (`FloatColumns` only) — append another `FloatColumns`.

- `other` — another `FloatColumns` with the same row count.

```python
allf = raw.floats().concat(raw.integers().to_floats())
```

**`to_floats(self) -> FloatColumns`** (`IntegerColumns` only) — cast every column to float.

**`to_signed(self) -> IntegerColumns`** (`BooleanColumns` only) — map True→1, False→−1, Null→0.

```python
bv = raw.booleans().to_signed().tensors().float()
```

### `StringColumns`

**`names(self) -> List[str]`** — the column names (alphabetical).

```python
cols = raw.strings().names()
```

**`get(self, name: str) -> StringColumn`** — extract one `StringColumn` by name.

- `name` — the column name to extract.

```python
lang = raw.strings().get("lang")
```

**`select(self, names: List[str]) -> StringColumns`** — subset to the named columns, in the given order.

- `names` — the column names to keep, in the desired output order.

```python
subset = raw.strings().select(["lang", "editor"])
```

**`filter(self, mask: torch.Tensor) -> StringColumns`** — keep the rows where `mask` is true.

- `mask` — a 1-D boolean tensor selecting the rows to keep.

```python
kept = raw.strings().filter(raw.get_boolean("active").tensor())
```

**`show(self) -> None`** — print the columns to stdout (debugging).

```python
raw.strings().show()
```

To encode several string columns, stack the per-column `to_categorical` results:

```python
cat = torch.stack([raw.get_string(n).to_categorical(self.vocabs[n]).tensor() for n in cat_cols], dim=1)  # [N, K] int64
```

---

## Tokenizer

Native text tokenization for `String()` columns. You load a HuggingFace `tokenizer.json` once in `__init__`, then call `.tokenize()` on a string column inside `source()`. The tokenizer.json blob is baked into the compiled `model.pt` — no separate artifact ships to agents and there is no catalog dependency. At training time tokenization runs as a native C++ op (the HuggingFace `tokenizers` Rust library), so no Python runs on the agent.

Migrating from 5.4.x: `build_train`'s `tokenizer=` and `features_emb=` parameters were removed in 5.5.0 (passing either raises `TypeError: build_train() got an unexpected keyword argument`) — a tokenizer is now ordinary state on a [`source=` object](#with-build_train), which also names its own output columns.

### `ifed.Tokenizer`

**`Tokenizer.from_file(path: str, max_len: int) -> Tokenizer`** — load a HuggingFace `tokenizer.json`. Call it in `__init__` and store it on the object that owns the source: the `source=` object under [`build_train`](#with-build_train), the model itself in a hand-written plan.

- `path` — path to a `tokenizer.json`. A relative path resolves against the compile's assets directory, which is the plan directory in directory mode and `Compiler(assets_dir=...)` otherwise.
- `max_len` — fixed sequence length. `tokenize()` pads shorter sequences and right-truncates longer ones to this length.
- **Returns** — a native `torch.classes.ifed.Tokenizer`. The vocabulary is frozen at load time.

```python
self.tok = ifed.Tokenizer.from_file("tokenizer.json", max_len=128)
```

The returned object exposes three accessors, all usable when sizing layers:

**`vocab_size(self) -> int`** — number of tokens in the vocabulary.

**`pad_id(self) -> int`** — the padding token id (used to pad-fill `input_ids`).

**`token_to_id(self, token: str) -> int`** — the id of a token, or `-1` if the vocabulary has no such token.

```python
self.emb = nn.Embedding(self.tok.vocab_size(), 256, padding_idx=self.tok.pad_id())
cls_id = self.tok.token_to_id("[CLS]")   # -1 if absent
```

The embedding table is a normal federated parameter — it trains and averages across agents like any other layer.

### Tokenizing in `source()`

Tokenize a `String()` column with [`StringColumn.tokenize`](#stringcolumn). It returns two tensors, both `[N, max_len]` int64:

- `input_ids` — token ids, pad-filled with `pad_id()`.
- `attention_mask` — `1` for real tokens, `0` for padding (the HuggingFace `BatchEncoding` convention).

`add_special_tokens=True` (the default) honors the tokenizer.json post-processor — for a BERT-style tokenizer this adds `[CLS]`/`[SEP]`. Pass `False` to omit them. Either way, sequences longer than `max_len` are right-truncated.

```python
class Reviews(ifed.Dataset):
    text  = String()
    label = Integer()

class Sentiment(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.AdamW(lr=2e-5)), batch_size=32)
        self.tok   = ifed.Tokenizer.from_file("tokenizer.json", max_len=128)
        self.emb   = nn.Embedding(self.tok.vocab_size(), 256, padding_idx=self.tok.pad_id())

    def source(self, data: Reviews) -> Dict[str, torch.Tensor]:
        input_ids, attention_mask = data.text.tokenize(self.tok)
        return {"input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor()}
```

Runnable plan: [pytorch-text-classification](../../examples/README.md#pytorch).

### With `build_train`

[`ifed.build_train`](../../../examples/pytorch-builder/README.md) has no `__init__` to load the
tokenizer in, so the tokenizer goes on the source. Besides a `Dataset` class and a free
`source()` function, `source=` takes an `ifed.Source` **instance** whose `forward` is the
`source()`: it becomes the model's `src` submodule, so the blob it holds is baked into `model.pt`
and travels to every agent. `ifed.Source` subclasses `torch.nn.Module` and adds nothing to it;
it is the base class `source=` requires, so which of the two roles a module plays is written
down. A module that subclasses `nn.Module` directly is refused, and the message says so.

```python
class Text(ifed.Source):
    def __init__(self, path: str, max_len: int):
        super().__init__()
        self.tok = ifed.Tokenizer.from_file(path, max_len)

    def forward(self, data: Reviews) -> Dict[str, torch.Tensor]:
        input_ids, attention_mask = data.text.tokenize(self.tok)
        return {"input_ids": input_ids, "attention_mask": attention_mask,
                "label": data.label.tensor()}

src  = Text(str(Path(__file__).with_name("tokenizer.json")), max_len=128)
plan = ifed.build_train(net=TextNet(src.tok.vocab_size(), src.tok.pad_id()), source=src,
                        target="label", loss=ifed.Loss.cross_entropy)
```

`forward` is read exactly as a free `source()` is: its annotations name the datasets the plan
reads, `self` aside, however many those are, and it returns one tensor per column. Nothing is tokenized
automatically: which fields are tokenized, and what the columns they produce are called, is all
in the body — which is what lets the net's own parameter names match.

`__init__` runs where you construct the module. In a compiled plan that is inside the plan's own
module body, which the loader runs with the plan directory as the working directory, so a
relative path there resolves against the plan directory — the same place a hand-written model's
`__init__` reads from. Build the plan yourself, in a script or a session, and the working
directory is your own instead, so `Path(__file__).with_name(...)` is the form that is right
either way. Sizing the embedding then reads the tokenizer the source already holds, so nothing
loads it twice.

A vocabulary, a lookup table, a list of thresholds and a registered buffer ride along the same
way. Three consequences:

- Everything it holds ships to every agent inside `model.pt`. A 5 MB tokenizer is nothing; a
  500 MB table is a download per agent per round.
- Its parameters are never trained — `strategy.seed` comes from `net=` alone — and a buffer an
  agent mutates during a round stays there: never aggregated, never sent back.
- Tensor state is CPU-only in practice. Both the agent and `plan.loss` move the model to the
  device before running `source()` over CPU views, so a `forward` that reads its own buffer or
  parameter raises a device mismatch on a GPU agent (issue #321). Non-tensor state — a tokenizer,
  a dict, a list — is unaffected.

What `source=` a module refuses, each with the fix in the message:

- a parameter with `requires_grad`. The `net.*` dump filter drops it, so round 2 fails with
  `state carries no parameter 'src.<name>'`; move it into `net=`, or call `requires_grad_(False)`
  on it if it is a fixed table.
- a scripted or traced module. Its `forward` annotations are gone by then, and a trace could
  never have run over a dataset view. Only `net=` takes a traced module.
- the same object as `net=` — one module cannot both train and transform.
- a module subclassing `nn.Module` directly instead of `ifed.Source`.
- no `forward` at all, which is also what a method named `source()` looks like — the name on
  the class is `forward`.
- a `forward` returning anything but `Dict[str, torch.Tensor]`, the `ifed.Rows` alias.
- a `forward` annotating no `Dataset`, the same refusal a free `source()` gets.

`TextNet.forward` must read the columns apart, because the cat'd tensor is float and token ids
are int64. Naming them as its parameters is how it does that — the shape a text model off the
shelf already has:

```python
def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor: ...
```

A parameter reads the column of exactly its own name, or none, however many there are. With
`source=` a `Dataset` class they are filled from the front, filling stops at the first parameter
naming no column, and the ones left over keep their defaults. With a written `source()` the
columns are not knowable here, so every parameter is bound by its own name unchecked:
`forward(input_ids, token_type_ids=None)` binds both, and `token_type_ids` fails when it is read
mid-round unless `source()` returns a column of that name. This shape refuses `features=`, since
the net picks the columns itself.

With a written `source()` — a function or a module — **one** parameter is the cat'd tensor.
`build_train` cannot know which columns such a source returns, so it cannot tell `forward(x)`
(every feature, cat'd) from `forward(input_ids)` (one column); it reads a lone parameter as the
first, and refuses one that names a numeric field of the dataset rather than guess. A net that
needs one column takes a second parameter and ignores it in the body:

```python
def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
    return self.fc(self.emb(input_ids).mean(dim=1))   # the mask column exists, the body skips it
```

`features=` is not the way out for ids: the cat'd tensor is `.float()`, so int64 ids named there
build fine and then reach `nn.Embedding` as floats mid-round. It is a way out only for float
columns. With `source=` a `Dataset` class the columns are the fields, which `build_train` does
know, so there a lone parameter does read the field of its own name.

`forward(self, data: Dict[str, torch.Tensor])` is `FederatedModel`'s own contract, not a shape
`build_train` fills; it is refused, and that model is written by hand.

A model `torch.jit.script` cannot compile — a Hugging Face class, or anything taking `**kwargs`
— goes in traced, and the trace keeps its argument names so they still bind:

```python
cfg  = BertConfig.from_pretrained("bert-base-uncased", num_labels=2, return_dict=False)
bert = BertForSequenceClassification.from_pretrained("bert-base-uncased", config=cfg).train()
plan = ifed.build_train(net=torch.jit.trace(bert, (ids, mask)), source=src,
                        target="label", loss=ifed.Loss.cross_entropy)
```

`return_dict=False` is what makes the output a tuple, whose first element is read as the
prediction; a traced dict output is refused, and it says so. The trace baking rules apply —
the mode it was traced in, the arguments it was traced with, the branches it took.

A free `source(data: MyDataset) -> Rows` function names its own columns too, and stays the shape
to write when the transform needs no state. It cannot be handed a tokenizer: a tokenizer is
state, and state is what the module shape is for.

---

## Parameter helpers

**`load_params(model: nn.Module, params: Dict[str, torch.Tensor]) -> None`** — load a state dict into the model (`strict=False`). Use inside `load()`.

- `model` — the model to load into (usually `self`).
- `params` — the parameter dict received from the server (`state.params`).

```python
def load(self, state: AgentState) -> None:
  load_params(state.params)
```

**`dump_params(model: nn.Module) -> Dict[str, torch.Tensor]`** — return the model's parameters as detached clones. With FedSGD (`optimizer=None`), returns gradients instead of weights. Frozen parameters (`requires_grad_(False)`) are elided by the compiler, so they never travel. Use inside `dump()`.

- `model` — the model to export from (usually `self`).

```python
def dump(self) -> AgentState:
  sc: Dict[str, float] = {}
  hist: Dict[str, List[float]] = {}
  return AgentState(params=dump_params(), metrics=MetricsBundle(scalars=sc, histograms=hist))
```

---

## Metrics

Agent-side accumulators, filled in `evaluate()` and serialized via `collect()`. All are TorchScript-compatible. See [metrics](metrics.md).

### `MetricsBundle`

**`MetricsBundle(scalars: Dict[str, float], histograms: Dict[str, List[float]])`** — the structured return of `collect()` and the type your `AgentState`/`AggrState` declare for `metrics`. `scalars` holds the suffixed tracked numbers; `histograms` holds per-bin curves (one `List[float]` per key). Read them with `state.metrics.scalars[...]` / `state.metrics.histograms[...]`. `collect()` also fills two optional fields the aggregation helpers consume: `histogram_edges` (bin boundaries per histogram key) and `avg_weights` (the `track_avg` denominator per `_avg` key).

**`bundle.after_train(name)`** / **`before_train(name)`** / **`after_epoch(name, epoch)`** / **`overall(name)`** — one scalar by the name it was tracked under, without the stage prefix or the reduction suffix, so the same call reads an agent bundle and an aggregated one. A missing name raises `KeyError` listing what that stage did report. `overall(name)` reads the keys with no stage prefix: `n`, `loss`. `after_epoch` takes the epoch it reads: one key is written per epoch, so there is no epoch-less form. The general form is **`bundle.scalar(name, at="after_train", epoch=None)`**, where `at` is `"overall"`, `"before_train"`, `"after_epoch"` or `"after_train"`.

**`bundle.histogram(name, at=..., epoch=...)`** / **`bundle.edges(name, ...)`** — one bin-count vector and the bin boundaries recorded with it (`None` if none were). **`bundle.names(at=...)`** and **`bundle.histogram_names(at=...)`** list what a stage reported, prefix and suffix stripped.

**`bundle + other`** — merges `scalars`, `histograms`, `histogram_edges` and `avg_weights` into a new bundle. A `scalars` or `histograms` key present on both sides raises `ValueError` naming the clashing keys instead of overwriting, so the `metrics += classification_metrics(metrics)` idiom fails at the merge when a tracked name collides with a derived one.

### `Metrics`

Generic accumulator with four scalar reductions plus a histogram. Scalar keys in `collect().scalars` are `{stage}_{name}_{suffix}`; the suffix (`_avg`/`_sum`/`_min`/`_max`) tells the server how to aggregate.

Because the key is plain concatenation, every `track_*` raises `ValueError` for a `name` that would forge a key another call owns: one starting with `before_train_`/`after_train_`/`after_epoch_` (the `ctx` supplies the prefix), or one the accumulator's own `update()` writes — see [reserved names](metrics.md#reserved-names). Plain `Metrics` reserves nothing, so `track_sum("n", ...)` there is the FedAvg weight base.

**`track_avg(self, name: str, value: float, ctx: EvalContext, weight: float = 1.0) -> None`** — track a mean: `sum(value * weight) / sum(weight)`.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar to record this call.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.
- `weight` — the denominator contributed by this call (default `1.0` = one call, one vote). Pass the batch's row count to make the mean exact over ragged batches; the accumulated denominator travels in `MetricsBundle.avg_weights` so `aggregate_metrics` pools across agents exactly instead of averaging per-agent means. Must be finite and non-negative — a negative, NaN or infinite weight raises `ValueError` (note that under TorchScript `1.0 / 0.0` yields `inf` instead of raising).

```python
self.metrics.track_avg("mse", F.mse_loss(out, tgt).item(), ctx)
self.metrics.track_avg("mse", F.mse_loss(out, tgt).item(), ctx, weight=float(tgt.numel()))
```

**`track_sum(self, name: str, value: float, ctx: EvalContext) -> None`** — track a sum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar to add this call.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_sum("n_outliers", 3.0, ctx)
```

**`track_min(self, name: str, value: float, ctx: EvalContext) -> None`** — track a running minimum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar compared against the current minimum.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_min("best_loss", loss.item(), ctx)
```

**`track_max(self, name: str, value: float, ctx: EvalContext) -> None`** — track a running maximum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar compared against the current maximum.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_max("peak_reward", reward.item(), ctx)
```

**`track_histogram(self, name: str, values: List[float], ctx: EvalContext) -> None`** — accumulate a per-bin list, summed element-wise across calls and (after `aggregate_metrics`) across agents.

- `name` — the histogram name (stage-prefixed in the collected key).
- `values` — the per-bin list; the same call site must always produce the same length.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_histogram("score", [3.0, 7.0, 12.0], ctx)
```

**`collect(self) -> MetricsBundle`** — bundle all tracked metrics (`scalars` + `histograms`) for `dump()`.

```python
return AgentState(params=dump_params(), metrics=self.metrics.collect())
```

### `BinaryMetrics`

**`BinaryMetrics(threshold: float = 0.0, auc_bins: int = 0)`** — binary classification confusion matrix, optionally with a score histogram for ROC-AUC and PR-AUC. Subclass of `Metrics` (so `track_*`/`collect` are available). Reserves `n`, `tp`, `fp`, `tn`, `fn`, `roc_pos`, `roc_neg` for `update()` — the last two regardless of `auc_bins`.

- `threshold` — decision boundary applied to the raw logits in `update()`: a row is predicted positive when `logit > threshold`. The default `0.0` corresponds to a sigmoid probability of 0.5 (since `sigmoid(0) = 0.5`); raise it to demand more confidence before predicting positive, lower it to predict positive more readily.
- `auc_bins` — number of equal-width buckets over `sigmoid(logit)` for the score histogram. `0` (default) tracks only the confusion matrix. When `> 0`, `update()` also accumulates one `roc_pos`/`roc_neg` `List[float]` per stage under `collect().histograms` (keys `{stage}roc_pos`/`{stage}roc_neg`), each summed element-wise across agents so [`classification_metrics`](#server-side-aggregation) adds pooled `roc_auc` and `pr_auc` (exact up to bin resolution — ≈1e-3 at 100, ≈1e-4 at 500). The histograms stay in the aggregated bundle and survive the `+=` merge, so `export()` can read them to plot the curve.

**`update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate TP/FP/TN/FN/N, plus the score histogram when `auc_bins > 0`.

- `logits` — raw pre-sigmoid model outputs; thresholded at `threshold` for the confusion matrix, binned through `sigmoid` for the histogram.
- `targets` — ground-truth labels (`0`/`1`).
- `ctx` — the `EvalContext` (stage/epoch) for this call.

```python
self.metrics = BinaryMetrics(auc_bins=100)   # omit auc_bins for confusion matrix only
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["target"], ctx)
```

Derive `accuracy`/`precision`/`recall`/`f1`/`fpr`/`fnr`/`tnr` (and `roc_auc` + `pr_auc` when `auc_bins > 0`) on the server with [`classification_metrics`](#server-side-aggregation); pass `target_tpr=` there to also pick a deployment threshold at a target recall.

### `MulticlassMetrics`

**`MulticlassMetrics(num_classes: int)`** — per-class confusion counts. Reserves `n`, `correct` and per-class `tp_{i}`/`fp_{i}`/`fn_{i}` for `update()`.

- `num_classes` — the number of classes.

**`update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate per-class counts.

- `logits` — `[batch, num_classes]` raw scores.
- `targets` — `[batch]` class indices.
- `ctx` — the `EvalContext` (stage/epoch) for this call.

```python
self.metrics = MulticlassMetrics(num_classes=10)
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

Derive with [`multiclass_metrics(metrics, num_classes)`](#server-side-aggregation).

### `RegressionMetrics`

**`RegressionMetrics()`** — squared/absolute error + target stats. Reserves `n`, `se`, `ae`, `target_sum`, `target_sq_sum` for `update()`.

**`update(self, predictions: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate error sums.

- `predictions` — the model's predicted values.
- `targets` — the ground-truth values.
- `ctx` — the `EvalContext` (stage/epoch) for this call.

```python
self.metrics = RegressionMetrics()
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["target"], ctx)
```

Derive `mse`/`mae`/`r2` with [`regression_metrics`](#server-side-aggregation).

---

## Server-side aggregation

Used in your module-level `aggregate()` callback. See [metrics](metrics.md) and [server callbacks](server-callbacks.md).

Each `*_metrics` function derives one group per stage prefix — no prefix, `before_train_`, `after_train_`, `after_epoch_`, `after_epoch_{i}_` — so a name that merely ends in `n`, such as a tracked `train_n`, is not a group. A bare `n` carrying none of the counts a function reads (the FedAvg weight base) derives nothing.

**`aggregate_metrics(metrics_list: list[MetricsBundle]) -> tuple[MetricsBundle, list[float]]`** — merge per-agent bundles: `scalars` by suffix (`_sum`→sum, `_avg`→avg, `_min`→min, `_max`→max, suffixes stripped), `histograms` element-wise sum (mismatched lengths raise `ValueError`). Returns the pooled raw counts; turn them into metrics with a `*_metrics` function.

- `metrics_list` — the per-agent bundles (`[s.metrics for s in agent_states]`). Every bundle must carry the same `scalars`, `histograms` and `avg_weights` key sets; a ragged bundle raises `ValueError` naming the divergent keys and which bundles hold or lack them.
- `_avg` pooling is `sum(value * weight) / sum(weight)` over the bundles' `avg_weights` denominators (`collect()` fills them); a bundle with no weight for a key counts as weight `1.0`, so bundles that carry none at all (hand-built) pool to an equal-weight mean. A non-finite or negative weight raises `ValueError` naming the bundle index.
- **Returns** — a `(bundle, weights)` tuple: the aggregated `MetricsBundle` plus the per-agent `weights`. The weights are **raw sample counts**, not normalized — each is the agent's `n`, and only an `n` tracked with `track_sum` (i.e. an `n_sum` key) qualifies. The round's own `n` — the count the gradient was taken over — wins; the latest evaluation stage's `n` stands in only when no agent reports a round `n`, and it tracks dataset size only while every agent evaluates the same fraction. An `n` tracked with any other reduction is ignored and the whole population falls back to uniform `1.0` weights. Pass them straight into `weighted_fedavg`, which normalizes them to sum to 1 internally.

```python
metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
metrics += multiclass_metrics(metrics, 3)
```

**`weighted_fedavg(param_dicts: list[dict[str, torch.Tensor]], weights: list[float], max_skipped: float = 1.0) -> dict[str, torch.Tensor]`** — weighted average of parameter dicts.

- `param_dicts` — the per-agent parameter dicts (`[s.params for s in agent_states]`).
- `weights` — the per-agent row counts, in the same order as `param_dicts` (normalized internally to sum to 1).
- **Returns** — the averaged parameter dict, ready to store on the new `ServerState`.
- **`max_skipped`** — how much of the round may be skipped before the round fails, as a share of `param_dicts`. `1.0` here averages whatever is left; `FedAvg(max_skipped=)` and `FedSgd(max_skipped=)` pass their own, which defaults to half. Skipping keeps one bad agent from failing a round, and this keeps a round that is mostly bad from passing as an average of it.
- **Raises** — `ValueError` only where no single agent is to blame: an empty `param_dicts`, no result surviving the skips below, more of them skipped than `max_skipped` allows, surviving weights that sum to zero or overflow a float when summed, and a parameter schema split with no majority (two different nets in one round is a task bug, not one bad agent).
- **Skips an unusable agent result** rather than fail the round, warning (`RuntimeWarning`) with the index and the reason: `params=None` or an empty params dict, a nan or inf under any key (the whole result is dropped, not just that key), a weight that is negative, not finite or not a number, no weight at all (a `weights` shorter than `param_dicts`), a weight a millionfold over the round's own median (an agent that outweighs its whole round *is* the average, not a share of it), or a parameter schema — names, shapes, dtypes — that the majority of the round disagrees with. The skipped agent's weight leaves the divisor too, so the survivors keep their relative shares, and a weight with no agent behind it is dropped the same way.

```python
params = weighted_fedavg([s.params for s in agent_states], weights)
```

**`classification_metrics(bundle: MetricsBundle, target_tpr: float | None = None) -> MetricsBundle`** — add `accuracy`/`precision`/`recall`/`f1` plus the rates `fpr` (`fp/(fp+tn)`), `fnr` (`fn/(fn+tp)`) and `tnr` (`tn/(tn+fp)`) from binary confusion counts, plus `roc_auc` (trapezoidal ROC area) and `pr_auc` (average precision) when a score histogram (`BinaryMetrics(auc_bins>0)`) is present. `recall` already serves as TPR, so no `tpr` key is emitted. Returns **only** the derived scalars (empty histograms); merge it into the aggregated bundle with `+=`: `metrics += classification_metrics(metrics)`.

- `bundle` — the aggregated `MetricsBundle` from `aggregate_metrics`.
- `target_tpr` — when set (requires `auc_bins>0`), also selects an operating point from the pooled ROC histogram: the highest threshold whose pooled TPR still clears `target_tpr`. Adds `tuned_threshold` (the threshold **as a logit**, ready for `BinaryMetrics(threshold=...)`), `tuned_tpr` and `tuned_fpr` per stage — `metrics += classification_metrics(metrics, target_tpr=0.95)`.
- `roc_auc`/`pr_auc` are `0.0` if a stage saw only one class. The `roc_pos`/`roc_neg` histograms stay in the aggregated bundle and survive the `+=` merge (read them in `export()` to plot the curve).
- **Requires** — a non-zero `n` plus at least one of `tp`/`fp`/`tn`/`fn` under the same prefix.

**`multiclass_metrics(bundle: MetricsBundle, num_classes: int) -> MetricsBundle`** — add `accuracy`, per-class `precision_{i}`/`recall_{i}`/`f1_{i}`, and `macro_*` from per-class confusion counts.

- `bundle` — the aggregated `MetricsBundle`.
- `num_classes` — the number of classes.
- **Requires** — a non-zero `n` plus `correct` under the same prefix.

```python
metrics, weights = aggregate_metrics(ms)
metrics += multiclass_metrics(metrics, 10)
```

**`regression_metrics(bundle: MetricsBundle) -> MetricsBundle`** — add `mse`/`mae`/`r2` from error sums. Call as `metrics += regression_metrics(metrics)`.

- `bundle` — the aggregated `MetricsBundle` from `aggregate_metrics`.
- **Requires** — a non-zero `n` plus `se` or `ae` under the same prefix.

---

## Local testing

From the `ifed.player` package — eager-mode helpers for play mode and ad-hoc runs. See [server callbacks — play mode](server-callbacks.md#play-mode).

**`play(plan_dir_or_file: str, agents: int | list[dict[str, list | str]] | None = None, iterations: int = 1, work_dir: str | None = None) -> ServerState`** — compile the plan and run the full pipeline (`init` → `prepare` → agent training → `aggregate` → `finalize`) in one process.

- `plan_dir_or_file` — path to the plan file (`__file__`) or its directory.
- `agents` — the agents to simulate, in one of two forms. A number is that many agents holding no data of their own (`agents=2`, for a plan whose datasets generate their rows). A list is one `{dataset_name: source}` dict per agent, so its length is the agent count; a `source` is either `[record_dict, ...]` written here or a path to a parquet file. One agent can hold both kinds, one per dataset. With no `agents` at all, one agent holding nothing.
- `iterations` — number of rounds to run.
- `work_dir` — directory to keep artifacts in; a temp dir is used when `None`.
- **Returns** — the final `ServerState` after the last iteration (inspect `.params`/`.metrics` at the call site).

```python
if __name__ == "__main__":
  play(agents=[{"Iris": [
    {"sepal_length": 5.1, "sepal_width": 3.5, "petal_length": 1.4, "petal_width": 0.2, "species": 0},
  ]}], iterations=2)
```

**`play_agent(plan_dir_or_file: str, agent_state: AgentState, dataset: tuple[str, list]) -> AgentState`** — run just one agent's training loop once.

- `plan_dir_or_file` — path to the plan file (`__file__`) or its directory.
- `agent_state` — the incoming `AgentState` (use `AgentState(params={}, metrics=MetricsBundle(scalars={}, histograms={}))` to start fresh). An empty `params` going *in* means "no weights to load"; an agent sending one *back* is an unusable result the round skips, as `weighted_fedavg` above describes.
- `dataset` — `(name, [record_dict, ...])` for the single agent.
- **Returns** — the `AgentState` the agent would upload (`dump()` output) after one local training pass.

```python
result = play_agent(__file__, AgentState(params={}, metrics=MetricsBundle(scalars={}, histograms={})), ("Iris", records))
```

---

## See also

- [Model](model.md) · [Datasets](datasets.md) · [Transforming data](virtual-datasets.md) · [Federate config](federate-config.md) · [Metrics](metrics.md) · [Server callbacks](server-callbacks.md)
- [Pitfalls](pitfalls.md) — TorchScript constraints that shape these APIs.
