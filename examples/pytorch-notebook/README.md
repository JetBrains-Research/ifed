# Notebook Submit

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Notebook Submit

`iris.ipynb` runs a federated plan from a Jupyter notebook with `ifed.submit()`. The model, the
`Iris` schema and the `init`/`prepare`/`aggregate`/`finalize` callbacks are defined in notebook
cells — no task directory, no `ifed` CLI, no JVM.

The model is the one from [Iris Classification](../pytorch-iris-classification/README.md), so the
two can be read side by side: same plan, different way of shipping it.

## What This Demonstrates

- **`ifed.Plan` + `ifed.submit()`** — compile, validate, upload and create a task from Python
- **`FederatedDatastore` vs `LocalDatastore`** — the same plan against a cluster or this process
- **Live notebook classes** — cell-defined `NamedTuple` states and callbacks travel in the plan bundle
- **`Task`** — `wait()` renders progress in place, `result()` returns the decoded `ServerState`

## Three things to know

- **The datastore decides where it runs.** `IFED_SERVER` selects it, defaulting to `prod`: `local`
  builds a `LocalDatastore` over `iris.parquet` and trains in this process; anything else is a
  driver URL or alias and builds a `FederatedDatastore`.
- **A federated run gets its data from the agents.** The notebook ships no data for them — the
  driver matches agents that already hold an `Iris` dataset with the inferred schema.
  `datastore.yaml` is what the simulated agents load; a real agent brings its own.
- **`runtime_version` is not auto-pinned.** It defaults to `"*"` — accept any agent runtime — which
  is what the driver documents for a client with no agent build of its own. `ifed task run` instead
  pins the agent-build major baked into the CLI; pass `runtime_version="2.*"` to reproduce that. The
  real compatibility axis is the C++ bridge ABI, and `engine_version` *is* auto-pinned from the
  installed `ifed-agent-abi`, so `"*"` here cannot open a bridge-hash mismatch.

## Setup

```bash
uv sync
uv run jupyter lab iris.ipynb
```

The first federated `ifed.submit()` opens a Google device-flow prompt and caches the credentials in
`~/.ifed/credentials.json`, the same file the `ifed` CLI uses. A local run needs no credentials.

## Running

Run the cells top to bottom. Cell 4 returns immediately with a task handle; cell 5 blocks until the
run finishes; cell 6 prints the aggregated parameter shapes.

```python
plan = ifed.Plan(model=IrisClassifier, init=init, prepare=prepare, aggregate=aggregate,
                 finalize=finalize)

datastore = ifed.FederatedDatastore(server="stgn", population="/hive", cardinality=2)
# or: ifed.LocalDatastore(datasets=[ifed.ParquetDataset("Iris", path="iris.parquet")] * 2)
#     — a LocalDatastore has no cardinality: one file per dataset per agent, so two
#       entries are two agents.

task = ifed.submit(plan, datastore, iterations=3)
task.wait()
state = task.result()
```

`submit()` applies a plan to a datastore: what code, to what data, how. The plan holds the code, the
datastore holds where the data lives and what an agent must have —
`FederatedDatastore(..., gpu=True, memory_mb=4096)` for requirements, and
`datasets=[ifed.FederatedDataset("Iris", min_count=100)]` to raise what an agent must hold.

A federated submit echoes the resolved requirements before it compiles, so the accepted runtime
range is visible rather than implicit:

```
requires: runtime_version='*', engine_version=['3.*']
```

`task.close()` stops the task unless it already finished, and then removes the local scratch
directory — so a notebook left open does not keep a task running. `task.cancel()` stops the task
and keeps the handle.

To own the loop instead of handing over an iteration count, open a session and step it — one cell
per iteration, each returning the state that iteration produced:

```python
run = ifed.session(plan, datastore)   # no iterations=
state = run.step(None)                # start from the plan's init() state
state = run.step(state)               # ...and the next one starts from what that returned
run.close()                           # a session never ends on its own
```

See [Manual Iterations](../pytorch-session/README.md).

## Checking the notebook still runs

`run.sh` takes the target as its argument, exports it as `IFED_SERVER`, and executes the notebook
unmodified. `nbconvert` exits non-zero if any cell raises, and `wait()`/`result()` raise on a failed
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
`iris.parquet`, and a result the notebook downloads and decodes. It differs from `stgn` only in
where the services live. The one client-side difference is artifact transfer — `ifed server` hands
out `Fs` storage rooted in its work dir, so `ifed.remote` copies files instead of PUTting them.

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

- [Script Submit](../pytorch-script/README.md) — the same plan from a plain Python script.
- [Iris Classification](../pytorch-iris-classification/README.md) — the same plan as a task directory.
- [PyTorch model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `source()`/`forward()`/`loss()`.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
