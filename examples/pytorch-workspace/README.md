# pytorch-workspace — multi-task uv workspace

A minimal [uv workspace](https://docs.astral.sh/uv/concepts/workspaces/) holding
two federated tasks that share one package:

```
pytorch-workspace/
├── pyproject.toml        # [tool.uv.workspace] members = shared, task-a, task-b
├── shared/               # iris_shared: the Iris schema + fedavg helper
│   └── src/iris_shared/__init__.py
├── task-a/               # regression: sepal_width ~ sepal_length
│   ├── plan.py           # from iris_shared import Iris, fedavg
│   └── iris.parquet
└── task-b/               # classification: species from all four features
    ├── plan.py           # from iris_shared import Iris, fedavg
    └── iris.parquet
```

Both tasks declare `iris-shared = { workspace = true }` and import `Iris`/`fedavg`
from it, so the dataset definition and aggregation rule live in exactly one place.
The single `.venv` is created at the workspace root by `uv`.

## Run

Point `--workspace` at the workspace root; the task directory is a member inside it:

```bash
ifed task run task-a --workspace . --server simulation
ifed task run task-b --workspace . --server simulation
```

`--workspace` makes IFED locate `.venv` at the workspace root, run `uv sync
--all-packages` there, and compile against that environment. `iris_shared` is a
path dependency the server cannot install, so the compiler pickles the code the
callbacks reach into the server plan bundle by value — the simulated/remote
server never imports `iris_shared` by name.
