# Supply your data

[IFED](../../../README.md) / [Docs](../../README.md) / [PyTorch](README.md) / Data

Declare the columns your task reads, then choose where each agent gets its rows. The [quickstart](quickstart.md) already declares an `Iris` dataset in `plan.py`.

## Describe a row

```python
import ifed

class Iris(ifed.Dataset):
    sepal_length = ifed.Float()
    sepal_width = ifed.Float()
    petal_length = ifed.Float()
    petal_width = ifed.Float()
    species = ifed.Integer()
```

`Float()` is a scalar float32 field; `Integer()` is a scalar int64 field. Use shapes for vector or image fields, such as `Float(4)` or `Float(3, 32, 32)`. `Boolean()`, `String()` and `Categorical()` cover other data types. See [field descriptors](reference/datasets.md#field-descriptors) for precision and shape options.

The dataset class is a schema, not the data itself. Names, types and shapes must match the supplied rows. The class name is also the default dataset name on remote agents.

## Start with rows

In `plan.py`, replace the local `rows = Iris.from_columns(...)` expression with:

```python
rows = Iris.from_rows([
    {"sepal_length": 5.1, "sepal_width": 3.5, "petal_length": 1.4,
     "petal_width": 0.2, "species": 0},
    {"sepal_length": 6.0, "sepal_width": 2.2, "petal_length": 4.0,
     "petal_width": 1.0, "species": 1},
    {"sepal_length": 6.3, "sepal_width": 3.3, "petal_length": 6.0,
     "petal_width": 2.5, "species": 2},
])
```

`from_columns()` is the equivalent constructor when your data is already organized as lists or tensors by column. Both constructors use the schema's types and shapes; integer fields require integers and boolean fields require booleans. Invalid values produce an error identifying the field.

## Give each local agent its own data

A `LocalDatastore` entry represents one agent. The quickstart reuses the same rows twice to check execution. For two separate data files, use:

```python
store = ifed.LocalDatastore(datasets=[
    Iris.from_parquet("agent_a.parquet"),
    Iris.from_parquet("agent_b.parquet"),
])
```

Create those files with the declared columns before running this snippet. Paths are relative to your script's working directory unless you provide absolute paths. Submit the same plan with this `store`.

Parquet types must match the schema. Pandas and PyArrow commonly write floating values as float64; use `Float(bits=64)` for those columns or cast the file's columns to float32. `from_parquet(..., transform=...)` can transform the loaded table; see the [constructor reference](reference/datasets.md#naming-the-data-a-script-runs-on).

The [training example](../../../examples/pytorch-builder/README.md) includes setup for a real Iris parquet file. Convert text species names to integer class labels before using the schema above, or encode them in a [source function](virtual-datasets.md).

## Use data already on agents

A remote datastore describes agents to select; it does not upload your local rows:

```python
store = ifed.FederatedDatastore(
    server="stgn",
    population="/hive",
    cardinality=2,
    datasets=[Iris.from_federation(min_count=30)],
)
```

This requires two available agents in that population with a compatible `Iris` dataset containing at least 30 rows each. Sign in with [`ifed login`](../../cli/login.md) before a remote run. Use the population and dataset names supplied by your deployment.

Omit `datasets=` to infer requirements from the plan. Use `Iris.from_federation(name="RegisteredIris")` when the registered dataset has another name. Options such as `slice=` and `version=` are in the [dataset constructor reference](reference/datasets.md#naming-the-data-a-script-runs-on).

## Next

[Prepare inputs](virtual-datasets.md) to filter or transform these rows. For a task reading several datasets per agent, see the [multi-dataset example](../../../examples/pytorch-multi-dataset/README.md).
