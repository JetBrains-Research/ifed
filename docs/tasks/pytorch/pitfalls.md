# Pitfalls

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Pitfalls

A short list of issues that bite first-time plan authors. Most come from TorchScript compilation having narrower rules than eager Python; the metrics ones come from federation, where a per-agent shortcut turns into a wrong task-level number.

## Flat layers

TorchScript compilation does **not** see custom helper classes defined alongside the model. If you build a wrapper module like:

```python
class MyEncoder(nn.Module):           # NOT seen by TorchScript
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(16, 16)
  def forward(self, x): ...

class MyModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
    self.enc = MyEncoder()           # will fail to script
```

…the script step fails because `MyEncoder` is not a known type at compilation time.

**Fix:** flatten the layers onto the model directly:

```python
class MyModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
    self.enc_fc = nn.Linear(16, 16)
```

Keep reference/policy submodules flat (`policy_fc1`, `ref_fc1`, …) and use a method on the model (`self._ref_score(...)`) to encapsulate logic instead of a submodule class.

## Class constants don't round-trip TorchScript

A class-level constant like:

```python
class Model(FederatedModel):
  beta = 0.1                       # class attribute
```

does not round-trip cleanly through `torch.jit.script`. The scripted module won't preserve it.

**Fix:** set it as an instance attribute in `__init__` with an explicit type:

```python
class Model(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)))
    self.beta: float = 0.1
```

## Multi-dataset alignment

When `source()` consumes multiple datasets, **IFED does not match their records for you.** Each dataset is passed in independently with its own row count and ordering — there is no implicit pairing of `data1[i]` with `data2[i]`.

**You own the alignment.** Reconcile the datasets inside `source()` and return a single `Dict[str, Tensor]` whose values all share one first dimension `N`. The usual tool is a key join (`a.join(b, on="id", how="inner")`), which pairs rows explicitly. Plain index-wise slicing (`a_col[:n]`, `b_col[:n]`) is only safe if you can *guarantee* row `i` of each dataset already refers to the same entity — don't rely on it otherwise, since per-agent row counts and ordering can differ.

Note this is a `source()`-level concern, not a per-batch one: you align the datasets once over the agent's full data, return one dict, and batches are sliced from that single aligned dict.

## Tensor shapes in `source()`

A scalar field's `.tensor()` is a `[N]` tensor, not `[N, 1]`. If your model wants a feature column, `unsqueeze(1)` (or build the matrix with `torch.stack([...], dim=1)`) inside `source()`:

```python
def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
  features = torch.stack([
    iris.sepal_length.tensor(),   # [N]
    iris.sepal_width.tensor(),
    iris.petal_length.tensor(),
    iris.petal_width.tensor(),
  ], dim=1)                      # [N, 4]
  return {"features": features, "label": iris.species.tensor()}
```

For vector fields declared with `Float(N)`, `.tensor()` is already `[N_records, N]` — no stacking needed.

## `int64` for class labels

Cross-entropy / NLL losses require `int64` targets. `Integer()` is stored as `int64`, but a `.long()` cast costs nothing and makes the intent explicit:

```python
return torch.nn.functional.cross_entropy(output, data["label"].long())
```

## `dump`, not `save`

The model's state-export method must be named `dump`, not `save` — `save` is reserved by the TorchScript module serializer (`torch::jit::Module.save`). Pair it with `load` (mirrors `pickle.dump` / `pickle.load`).

## Helper scripts run on the server — prefix them with `_`

A plan may span several `.py` files in the task directory; IFED loads and **executes every one of them** on the server (in embedded CPython) to discover callbacks and state types wherever you put them. The server runs in a **read-only sandbox**, so a standalone helper with top-level side effects — e.g. a one-time data generator that calls `safetensors.save_file(...)` at import — crashes there with `Read-only file system`. (It passes locally, where the filesystem is writable, which makes the trap easy to miss.)

**Fix:** prefix non-plan files with an underscore. The loader skips any `_*.py` file (and `_*`/`.` package directory), so it never reaches the server:

```
my_task/
├── plan.py            # loaded on the server
├── model.py           # loaded on the server
└── _create_data.py    # ignored — run it yourself: python _create_data.py
```

## `track_avg` counts calls, not records

`track_avg(name, value, ctx)` divides by the number of calls. Called once per batch, the ragged final batch (say 3 rows) weighs exactly as much as every full one (say 64 rows), so the reported mean is not the mean over records — and the same skew repeats when the server pools per-agent means.

**Fix:** pass the batch's row count as `weight`. The denominator travels with the metric, so both the per-agent mean and the pooled one are exact:

```python
def evaluate(self, output, data, ctx: EvalContext) -> None:
  loss = F.cross_entropy(output, data["label"].long())
  self.metrics.track_avg("loss", loss.item(), ctx, weight=float(data["label"].numel()))
```

A count is not an average: track it with `track_sum`, which needs no denominator and pools by addition.

```python
self.metrics.track_sum("n_outliers", float(mask.sum().item()), ctx)   # not track_avg
```

## Every agent must report the same metric keys

`aggregate_metrics` requires identical `scalars`, `histograms` and `avg_weights` key sets across the agents and raises `ValueError` on a ragged bundle. The usual cause is a data-dependent `track_*` call:

```python
def evaluate(self, output, data, ctx: EvalContext) -> None:
  if data["label"].sum() > 0:                      # agents without positives report nothing
    self.metrics.track_avg("pos_score", ..., ctx)
```

**Fix:** track unconditionally and encode "nothing happened" in the value — `track_sum` a `0.0` count, or track the numerator and denominator separately and divide on the server.

The other cause is an agent that evaluated nothing: a `source()` returning no records, or too few to carve an evaluation split (see [`dataset_frac`](federate-config.md#evaluation)). The error names the bundle index, which is the agent's position in the aggregate's state list.

## See also

- [Model](model.md) — TorchScript constraints in detail.
- [Metrics](metrics.md) — accumulators, reductions, and server-side pooling.
- [Datasets](datasets.md) — column descriptors and the `source()` column API.
- [Transforming data in `source()`](virtual-datasets.md) — feature engineering and alignment.
- [RL recipes](rl-recipes.md) — building auxiliary tensors in `source()`.
