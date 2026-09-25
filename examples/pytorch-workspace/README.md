# Shared Python package

A uv workspace contains `iris-shared` and two tasks: regression and classification. Both import the same dataset and datastore helper through normal Python imports. Each uses `build_train`; `run_tasks.py` executes both. This also demonstrates multi-file task code without directory discovery.

## Run

From this directory:

```bash
uv sync
./setup.sh
uv run python run_tasks.py --server local
```

For a local simulation:

```bash
./run.sh simulation
```

For an existing federation, pass `stgn`, `prod`, or a server URL in place of `local`. Its agents must provide the declared datasets. `IFED_POPULATION` defaults to `/hive`.

Additional options:

```bash
uv run --package iris-regression python task-a/plan.py --server local
uv run --package iris-classification python task-b/plan.py --server local
```

For remote task attachment, see the [builder example](../pytorch-builder/README.md#attach-to-a-remote-task) and [session example](../pytorch-text-session/README.md#attach-and-continue).
