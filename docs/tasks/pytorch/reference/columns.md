# Column operations

[PyTorch](../README.md) / [Reference](../sdk-reference.md) / Column operations

## Columns

The snippets below are expressions inside a source function. Column objects are what you manipulate inside `source()`. Singular types wrap one field with shape `[N, ...]`; plural types retain several named fields and materialize them as `[N, K]` on request. In every signature below, `self` is the column object you got from a getter like `raw.get_float("score")` or `raw.floats()`.

### Common single-column methods

`FloatColumn`, `IntegerColumn`, `BooleanColumn`, and `CategoricalColumn` each expose the four methods below with identical behavior. `tensor` differs by type and is documented per type. (`StringColumn` is different — see its section.)

**`len(self) -> int`** — number of rows.

```python
n = raw.get_float("score").len()
```

**`is_null(self) -> Tensor`** — `[N]` bool row mask, true where the field is null/missing, including vector and matrix fields.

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

Reductions (`min`, `max`, `percentile`, `iqr`) consider all finite components of the field. A null row excludes every component in that row.

**`tensor(self) -> Tensor`** — the float field tensor with its original `[N, ...]` shape.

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

**`tensor(self) -> Tensor`** — the integer field tensor with its original `[N, ...]` shape.

```python
ages = raw.get_integer("age").tensor()
```

**`to_float(self) -> FloatColumn`** — cast to a `FloatColumn` (enables `percentile`/`iqr`/`robust_scale`).

```python
raw.get_integer("age").to_float().robust_scale(m, f, 3.0)
```

### `BooleanColumn`

**`tensor(self) -> Tensor`** — the boolean field tensor with its original `[N, ...]` shape.

```python
active = raw.get_boolean("active").tensor()
```

**`to_signed(self) -> IntegerColumn`** — map True→1, False→−1, Null→0.

```python
feat = raw.get_boolean("active").to_signed().tensor().float()
```

### `CategoricalColumn`

**`tensor(self) -> Tensor`** — the indices with their original `[N, ...]` shape; `0`=UNK, `1`=NULL, `2+`=known categories.

```python
idx = raw.get_categorical("group").tensor()
```

### `StringColumn`

String columns are not tensors and can't go into the training dict directly. Use them inside `source()` to derive tensors — encode with `to_categorical`, hash with `hash`, or build boolean masks with `eq`/`contains`/`starts_with`/`match` — and return those.

**`len(self) -> int`** — number of rows.

```python
n = raw.get_string("lang").len()
```

**`get(self, i: int) -> Optional[str]`** — the string at row `i`, or `None` for a null/missing value. A valid empty string returns `""`.

- `i` — the row index.

```python
first = raw.get_string("lang").get(0)
if first is not None:
    length = len(first)
```

**`is_null(self) -> Tensor`** — `[N]` bool row mask, true for null/missing strings.
String columns retain this mask through dataset access, selection, filtering and
joins. Unmatched outer-join rows are null. All four string predicates below return
false for null rows, including comparisons with `""` and patterns that match empty
strings.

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

**`unique(self, min_count: int = 1) -> List[str]`** — distinct non-null values (including `""`), returned **sorted lexicographically ascending** (sorted internally — you don't sort the result yourself). Build vocabularies with this; the lexicographic order makes the vocabulary deterministic across agents.

- `min_count` — drop values occurring fewer than this many times.
- **Returns** — the deterministic vocabulary list; pass it straight to `to_categorical`.

```python
vocab = raw.get_string("lang").unique(10)
```

**`hash(self) -> IntegerColumn`** — FNV-1a int64 hash, retaining the input null mask. Null rows have zero as their placeholder value; use `is_null()` to distinguish them. Collisions are possible; join on the original string column to preserve equality.

```python
key = raw.get_string("request_id").hash()
```

**`to_categorical(self, vocab: List[str]) -> CategoricalColumn`** — encode to indices (`0`=UNK, `1`=NULL, `2+`=vocab).

- `vocab` — the ordered list of known category strings. An empty string is a valid category if included; otherwise it becomes UNK. Only null/missing values become NULL.

```python
cat = raw.get_string("lang").to_categorical(["Python", "Java", "Go"])
```

**`tokenize(self, tok: Tokenizer, add_special_tokens: bool = True) -> Tuple[Tensor, Tensor]`** — tokenize each string with an [`ifed.Tokenizer`](#tokenizer). See [Tokenizer](#tokenizer) for the full contract.

- `tok` — an `ifed.Tokenizer` (loaded in `__init__`).
- `add_special_tokens` — `True` (default) applies the tokenizer.json post-processor (e.g. adds `[CLS]`/`[SEP]`); `False` omits them.
- **Returns** — `(input_ids, attention_mask)`, both `[N, max_len]` int64. `input_ids` is pad-filled with `tok.pad_id()`; `attention_mask` is `1` for real tokens, `0` for padding. Truncation preserves enabled special tokens and follows the configured direction (right by default). Null rows are entirely padding with zero attention and no special tokens. Valid empty strings are encoded normally, including special tokens when enabled. Use the column’s `is_null()` mask if downstream code needs to distinguish nulls from empty inputs that produce no tokens.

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

`FloatColumns`, `IntegerColumns`, `BooleanColumns`, `CategoricalColumns` hold ordered fields of the same type. Each field retains its shape `[N, ...]` and its `[N]` row null mask. Selection, filtering, concatenation, and type conversions preserve field boundaries.

Shared methods (`self` is the plural column object):

**`tensors(self) -> Tensor`** — materialize a new `[N, K]` feature matrix by flattening each field's dimensions after the row dimension and concatenating in field order. `K` is the total number of components, not the number of named fields. For example, a `[N, 2, 3]` field contributes six components and a scalar `[N]` field contributes one. Empty collections return `[N, 0]`; zero-row fields retain their component widths.

Each call allocates a matrix. Mutating it does not change the fields. `get()` accesses the retained tensor without building that matrix; tensors can share storage with the source dataset when no dtype conversion was needed.

```python
features = raw.floats().tensors()   # [N, K]
```

**`names(self) -> List[str]`** — field names in collection order. Dataset accessors start in alphabetical order; selection uses the requested order and concatenation appends right-hand fields.

```python
cols = raw.floats().names()
```

**`len(self) -> int`** — number of rows.

```python
n = raw.floats().len()
```

**`is_null(self) -> Tensor`** — `[N, K]` bool mask matching `tensors()`, with each field’s row null mask repeated across its components.

```python
missing = raw.floats().is_null()
```

**`show(self) -> None`** — print the columns to stdout (debugging).

```python
raw.floats().show()
```

**`get(self, name: str) -> <single column>`** — extract the complete field by name. Its `tensor()` retains the original `[N, ...]` shape and `is_null()` returns `[N]`.

- `name` — the column name to extract.

```python
score = raw.floats().get("score")
```

**`select(self, names: List[str]) -> <same plural type>`** — subset to the named columns, **in the given order**.

- `names` — unique field names to keep, in the desired output order. Duplicate names are rejected. An empty selection preserves the row count.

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

- `other` — another `FloatColumns` with the same row count. Right-hand names that also occur on the left receive `_right`. If the resulting names still collide, concatenation fails.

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

- `names` — unique field names to keep, in the desired output order. Duplicate names are rejected. An empty selection preserves the row count.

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

See the [text guide](../text.md) for builder usage.

### `ifed.Tokenizer`

**`Tokenizer.from_file(path: str, max_len: int) -> Tokenizer`** — load a HuggingFace `tokenizer.json`. Call it in `__init__` and store it on the object that owns the source: the `source=` object under [`build_train`](../text.md), the model itself in a hand-written plan.

- `path` — path to a `tokenizer.json`. The file is read when `from_file` is called. Prefer an absolute path or `Path(__file__).with_name("tokenizer.json")`.
- `max_len` — fixed sequence length, including special tokens (1–65536). It overrides serialized length and padding-multiple settings. Truncation and padding follow their configured directions (right by default); truncation uses no overlapping windows. Configured padding uses its token and ID; otherwise `[PAD]` must exist in the vocabulary. A length too small for the enabled special tokens raises `TOKENIZER_CONFIG_INVALID` when encoding.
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
