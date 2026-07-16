# Functional Regression (Interactive Task)

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Functional Regression

The same Iris regression as [pytorch-regression](../pytorch-regression/README.md), driven
through the **interactive-task API**: the training loop runs in your process, and every
`run.iterate(ModelState(params)).result()` executes one federated round on the platform.

## What This Demonstrates

- **`ifed.FunctionalModel`** — a jit-compatible `FederatedModel` constructed from a
  functional loss (`loss(params, data)`) with explicit parameters; agents run standard
  FedSGD gradients through the compiled TorchScript plan.
- **One compiled PyTorch plan** — `ifed.pytorch.compile` packages the model and the
  default server callbacks independently of any population or transport.
- **One declarative interactive task** — `Task` combines that plan with the native
  `Population` and `ComputationPolicy`. `Client.create_task` registers a waiting task; it
  does not run a callback or start an iteration.
- **The interactive loop** — every locally owned parameter state is wrapped in `ModelState`,
  passed to `iterate`, and updated with an ordinary local SGD step after the summed gradient
  result returns.

## Run it

In ifed 4.0 the `Client` no longer discovers or launches a simulation. There are two
local ways to run, and `main.py` supports both:

**Explicit `ifed.Simulation`** — when no endpoint is given, the script starts a real
local IFED stack (two split Iris agents built from `datasets.yaml`), receives its
endpoint, and constructs the same endpoint-only `Client` used for deployments:

```bash
# Run from this example directory.
uv sync
uv run python main.py                 # Simulation yields a URL for Client(server=...)
```

**Supervised by `ifed run`** — the runner discovers the nearest `simulation.yaml`,
starts the stack, injects `IFED_SERVER`, and owns the task for the child's lifetime.
`main.py` then takes the `ifed run`-injected endpoint and never opens its own
simulation:

```bash
ifed run main.py --                   # runner owns the simulation + the task
```

Against a live stack:

```bash
# 1. start the platform and an agent hive holding Iris data
docker-compose up --build          # from the repo root
ifed data store --spec datasets.yaml   # feed each agent (see docs/cli/data.md)

# 2. drive the loop against the driver
uv run python main.py --endpoint http://localhost:55004 --population /hive
# or, supervised:
ifed run main.py --server http://localhost:55004 -- --population /hive
```

`run.task_id` printed at start is a regular task id — `ifed task status <id>` and
`ifed task logs <id>` work while the loop runs.

## Files

- `main.py` — the functional loss, task declaration, and local SGD loop.
- `simulation.yaml` — the local agent topology + Iris data discovered by `ifed run`.
- `datasets.yaml` — Iris records for feeding real agents in the remote path.
- `pyproject.toml` — editor venv + dependency pins (checked against the server catalog).
