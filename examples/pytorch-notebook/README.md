# Notebook Submit

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Notebook Submit

`iris.ipynb` submits a federated task from a Jupyter notebook with `ifed.submit()`. The model, the
`Iris` schema and the `init`/`prepare`/`aggregate`/`finalize` callbacks are defined in notebook
cells — no task directory, no `ifed` CLI, no JVM.

The model is the one from [Iris Classification](../pytorch-iris-classification/README.md), so the
two can be read side by side: same plan, different way of shipping it.

## What This Demonstrates

- **`ifed.submit()`** — compile, validate, upload and create a task straight from Python
- **Live notebook classes** — cell-defined `NamedTuple` states and callbacks travel in the plan bundle
- **`Task`** — `wait()` renders progress in place, `result()` returns the decoded `ServerState`

## Three things to know

- **It always submits to a server.** The target comes from `IFED_SERVER`, defaulting to `prod`.
  There is no in-process simulation mode — for a local run, start `ifed server` and a couple of
  `ifed agent` processes and point `IFED_SERVER` at the URL the server printed. `run.sh simulation`
  does exactly that.
- **The agents supply the data.** There is no local dataset in the notebook — the driver matches
  agents that already hold an `Iris` dataset with the inferred schema. `datastore.yaml` is what the
  simulated agents load; a real agent brings its own.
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

The first `ifed.submit()` opens a Google device-flow prompt and caches the credentials in
`~/.ifed/credentials.json`, the same file the `ifed` CLI uses.

## Running

Run the cells top to bottom. Cell 4 returns immediately with a `Task`; cell 5 blocks until the
task finishes; cell 6 prints the aggregated parameter shapes.

```python
task = ifed.submit(model=IrisClassifier, init=init, prepare=prepare, aggregate=aggregate,
                   finalize=finalize, population="/hive", cardinality=2, iterations=3,
                   server=os.environ.get("IFED_SERVER", "prod"))
task.wait()
state = task.result()
```

`submit()` echoes the resolved requirements before it compiles, so the accepted runtime range is
visible rather than implicit:

```
requires: runtime_version='*', engine_version=['2.*']
```

`task.cancel()` stops the remote task; `task.close()` only removes the local scratch directory.

## Checking the notebook still runs

`run.sh` takes the target as its argument, exports it as `IFED_SERVER`, and executes the notebook
unmodified. `nbconvert` exits non-zero if any cell raises, and `wait()`/`result()` raise on a failed
task, so a clean exit means the federated run finished and the state decoded:

```bash
./setup.sh              # uv sync, and download iris.parquet for the simulated agents
./run.sh simulation     # local `ifed server` + two `ifed agent` processes, no cluster
./run.sh stgn           # a real server ('prod' or a base URL also work); needs credentials
```

`simulation` is a real federated run: a real driver, a real assigner, two real agents that train on
`iris.parquet`, and a result the notebook downloads and decodes. It differs from `stgn` only in
where the services live. The one client-side difference is artifact transfer — `ifed server` hands
out `Fs` storage rooted in its work dir, so `ifed.remote` copies files instead of PUTting them.

`test` mode is declined with exit 63, the code `examples/test.sh` reads as "this mode does not
apply": `ifed task play` needs a plan directory, and here the notebook is the plan.

Both scripts prefer this checkout over the published packages, and fall back when it has nothing
built: `setup.sh` installs from `engine/pytorch/python/dist` if wheels are there, and `run.sh` uses
`engine/pytorch/agent/build/native-libs` as the bridge if that directory exists. So testing a
working-tree SDK needs no environment variables, only the build:

```bash
make -C ../../engine/pytorch/python wheels-pure
./setup.sh && ./run.sh simulation
```

## See also

- [Iris Classification](../pytorch-iris-classification/README.md) — the same plan as a task directory.
- [PyTorch model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `source()`/`forward()`/`loss()`.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
