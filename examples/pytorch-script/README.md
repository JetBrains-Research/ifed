# Script Submit

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Script Submit

`iris.py` runs a federated plan from a plain Python script with `ifed.submit()`. The model, the
`Iris` schema and the `init`/`prepare`/`aggregate`/`finalize` callbacks are module-level definitions
in that one file — no task directory, no `ifed` CLI, no JVM.

Same plan as [Notebook Submit](../pytorch-notebook/README.md), without the notebook: the classes
travel by value either way, because a `__main__` module is not importable on the executor.

## What This Demonstrates

- **`ifed.Plan` + `ifed.submit()`** — compile, validate, upload and create a task from Python
- **`FederatedDatastore` vs `LocalDatastore`** — the same plan against a cluster or this process
- **`with submit(...) as task`** — leaving the block stops the task and removes the scratch dir
- **`Task`** — `wait()` prints progress, `result()` returns the decoded `ServerState`

## Three things to know

- **The datastore decides where it runs.** `argv[1]` (then `IFED_SERVER`, then `prod`) selects it:
  `local` builds a `LocalDatastore` over `iris.parquet` and trains in this process; anything else
  is a driver URL or alias and builds a `FederatedDatastore`.
- **A federated run gets its data from the agents.** The script ships no data for them — the driver
  matches agents that already hold an `Iris` dataset with the inferred schema. `datastore.yaml` is
  what the simulated agents load; a real agent brings its own.
- **`runtime_version` is not auto-pinned.** It defaults to `"*"` — accept any agent runtime — which
  is what the driver documents for a client with no agent build of its own. `ifed task run` instead
  pins the agent-build major baked into the CLI; pass `runtime_version="2.*"` to reproduce that. The
  real compatibility axis is the C++ bridge ABI, and `engine_version` *is* auto-pinned from the
  installed `ifed-agent-abi`, so `"*"` here cannot open a bridge-hash mismatch.

## Setup

```bash
uv sync
```

The first federated `ifed.submit()` opens a Google device-flow prompt and caches the credentials in
`~/.ifed/credentials.json`, the same file the `ifed` CLI uses. A local run needs no credentials.

## Running

```bash
uv run python iris.py local      # this process, over iris.parquet
uv run python iris.py            # prod
uv run python iris.py stgn
IFED_SERVER=stgn uv run python iris.py
```

`submit()` applies a plan to a datastore: what code, to what data, how. `wait()` blocks until the
run finishes, and `result()` returns the final `ServerState` — downloaded and decoded for a
federated run, computed in place for a local one:

```python
PLAN = ifed.Plan(model=IrisClassifier, init=init, prepare=prepare, aggregate=aggregate,
                 finalize=finalize)

store = ifed.FederatedDatastore(server="stgn", population="/hive", cardinality=2)
# or: ifed.LocalDatastore(datasets=[ifed.ParquetDataset("Iris", path="iris.parquet")] * 2)
#     — a LocalDatastore has no cardinality: one file per dataset per agent, so two
#       entries are two agents. ifed.BuiltInDataset("Iris", rows) takes the records
#       themselves, one {field: value} dict per row, and needs no file.

with ifed.submit(PLAN, store, iterations=3) as task:
  task.wait()
  state = task.result()
```

Requirements live on the federated datastore — `FederatedDatastore(..., gpu=True, memory_mb=4096)`,
and `datasets=[ifed.FederatedDataset("Iris", min_count=100)]` to raise what an agent must hold.

A federated submit prints the resolved requirements before compiling, so the accepted runtime range
is visible rather than implicit:

```
requires: runtime_version='*', engine_version=['2.*']
```

Leaving the `with` block calls `task.close()`, which stops the task unless it already finished and
then removes the local scratch directory. Pass `keep=True` to `submit()` to keep that directory for
inspection; call `task.cancel()` to stop the task without closing the handle.

## Checking the example still runs

`run.sh` passes the target to the script and reports the outcome. `iris.py` raises on a failed
task, so a clean exit means the run finished and the state decoded:

```bash
./setup.sh              # download iris.parquet
./run.sh test           # LocalDatastore: this process, no server, no agents
./run.sh simulation     # local `ifed server` + two `ifed agent` processes, no cluster
./run.sh stgn           # a real server ('prod' or a base URL also work); needs credentials
```

`test` is the local path: the same compile, the same prepare/train/aggregate/finalize loop, run
in-process over `iris.parquet` — no driver, no assigner, no agent processes.

`simulation` is a real federated run: a real driver, a real assigner, two real agents that train on
`iris.parquet`, and a result the script downloads and decodes. It differs from `stgn` only in where
the services live. The one client-side difference is artifact transfer — `ifed server` hands out
`Fs` storage rooted in its work dir, so `ifed.remote` copies files instead of PUTting them.

A local target (`test`, `simulation`, `docker`) prefers this checkout over the published packages
and falls back when it has nothing built: `run.sh` installs from `engine/pytorch/python/dist` if
wheels are there, and uses `engine/pytorch/agent/build/native-libs` as the bridge if that directory
exists. A remote target always installs the published packages, so it exercises them the way a
consumer's install does. So testing a working-tree SDK needs no environment variables, only
the build:

```bash
make -C ../../engine/pytorch/python wheels-pure
./setup.sh && ./run.sh simulation
```

## See also

- [Notebook Submit](../pytorch-notebook/README.md) — the same plan from a Jupyter notebook.
- [Manual Iterations](../pytorch-session/README.md) — the same plan with the loop on the client.
- [Iris Classification](../pytorch-iris-classification/README.md) — the same plan as a task directory.
- [PyTorch model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `source()`/`forward()`/`loss()`.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
