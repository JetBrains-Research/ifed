# Datasets

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Datasets

A dataset is declared by subclassing `ifed.Dataset` and listing its fields with `field()` descriptors. The metaclass auto-generates a sibling `Foo.Record` NamedTuple you use for inline data and tests.

## Declaring a dataset

```python
from ifed import Dataset, field

class Iris(Dataset):
  sepal_length = field(float)
  sepal_width = field(float)
  petal_length = field(float)
  petal_width = field(float)
  species = field(int)
```

This single class definition gives you two things:

- **`Iris`** — the batch-level type. When used as a parameter annotation (`forward(self, data: Iris)`), it represents the per-batch view: `data.sepal_length` is a `[batch_size]` tensor.
- **`Iris.Record`** — an auto-generated NamedTuple with the same field names. Used in `make()` builders and for hand-written test data: `Iris.Record(sepal_length=..., species=...)`.

The dataset name in `task.yaml` and `simulation.yaml` is the class name verbatim (`Iris`). It must be **PascalCase**.

## Field types

| Form                    | Tensor dtype | Shape per record  |
|-------------------------|--------------|-------------------|
| `field(float)`          | `float32`    | scalar            |
| `field(int)`            | `int64`      | scalar            |
| `field(float, size=N)`  | `float32`    | `[N]` vector      |
| `field(int, size=N)`    | `int64`      | `[N]` vector      |

For multidimensional records, store as a flat vector and reshape inside `forward()`.

> Use `field(...)` not `field(shape=[...])` — the older `shape=` form has been removed.

## State variables

If you need scratch state inside a builder (counters, limits, accumulators) that is **not** a data column, use `state(dtype)`. State is per-builder-instance and persists across `make()` calls within one agent's federate round.

```python
from ifed import Dataset, field, state

class Synthetic(Dataset):
  x = field(float, size=4)
  label = field(int)

  counter = state(int)   # persists across make() calls; not a data field
  limit = state(int)
```

`state()` does not appear in the schema, so the C++ training loop ignores it — agents do not ship state values back to the server.

> **Naming gotcha:** if you write `state = field(float, size=4)` for an "obs" column you also need to count generation steps with `counter = state(int)` — the class-body name `state` collides with `ifed.state`. Pick a different name like `obs` for the column. See [pitfalls](pitfalls.md#shadowing-state).

## Schema and version matching

Schema is `(field name → dtype)`. When `task.yaml` does not pin `version` for a dataset, all stored versions whose schema is a superset of the plan's record class are concatenated. See [task.yaml: automatic version resolution](../task-yaml.md#automatic-version-resolution) for the canonical rules.

## `Foo.Record` for inline data and tests

The auto-generated `Iris.Record` NamedTuple is what you use to hand-craft records, e.g. inside `test()`:

```python
record = Iris.Record(
  sepal_length=torch.tensor(5.1),
  sepal_width=torch.tensor(3.5),
  petal_length=torch.tensor(1.4),
  petal_width=torch.tensor(0.2),
  species=torch.tensor(0),
)
```

Each field is a single-element tensor (or whatever dtype you declared with `size=N`).

## Using a dataset in `forward()` / `loss()`

Type-annotate the parameter with the `Dataset` subclass. The compiler does the rest:

```python
def forward(self, data: Iris) -> torch.Tensor:
  return self.fc2(torch.relu(self.fc1(torch.cat([
    data.sepal_length.unsqueeze(1),
    data.sepal_width.unsqueeze(1),
    data.petal_length.unsqueeze(1),
    data.petal_width.unsqueeze(1),
  ], dim=1))))
```

For multiple datasets, declare multiple typed parameters in `forward()` and/or `loss()`:

```python
def forward(self, iris: Iris, weights: SelfTest) -> torch.Tensor: ...
def loss(self, output, iris: Iris, weights: SelfTest) -> torch.Tensor: ...
```

## Pushing data into datasets

For real agents (not simulation), data is pushed into the typed datastore via the **JVM** agent SDK — there is no Python push API. PyTorch plans consume datasets that a JVM-based agent process has populated separately. See [agent SDK](../../dev/agent-sdk.md) for the `@Dataset` annotation and `agent.dataset<T>()` API. For simulation, see [data sources](../data-sources.md) instead.

## See also

- [Model](model.md) — how `data: Iris` is wired by the compiler.
- [Virtual datasets](virtual-datasets.md) — `make()` builders that produce a Dataset from another (or from scratch).
- [task.yaml](../task-yaml.md) — declaring `datasets:` requirements.
- [Data sources](../data-sources.md) — populating datasets in simulation.
- [Agent SDK](../../dev/agent-sdk.md) — pushing data into datasets from a real agent.
