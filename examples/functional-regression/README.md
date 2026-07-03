# Functional Regression (Interactive Task)

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Functional Regression

The same Iris regression as [pytorch-regression](../pytorch-regression/README.md), driven
through the **interactive-task API**: the training loop runs in your process, and every
`task.run_iteration(state)` executes one federated round on the platform.

## What This Demonstrates

- **`ifed.FunctionalModel`** — a jit-compatible `FederatedModel` constructed from a single
  functional loss (`loss_fn(params, data)`) with explicit parameters; agents run standard
  FedSGD gradients through the normal compiled TorchScript plan.
- **Pickled server callbacks** — `init` / `prepare` / `aggregate` / `finalize` submitted as
  cloudpickled objects. The custom `aggregate` here applies **per-client clipping** before
  summation: the round result's sensitivity to any one client is bounded, which is exactly
  the contract a central-DP mechanism (e.g. opaque) calibrates its noise against.
- **The interactive loop** — noise injection and the optimizer step stay local, next to your
  accounting; only the gradient computation is federated.

## Run it

In-process (no services; real compile, real pickles, real native training):

```bash
uv sync
uv run python main.py
```

Against a live stack:

```bash
# 1. start the platform and an agent hive holding Iris data
docker-compose up --build          # from the repo root
ifed data store --spec datasets.yaml   # feed each agent (see docs/cli/data.md)

# 2. drive the loop against the driver
uv run python main.py --endpoint http://localhost:55004 --population /hive
```

`task.task_id` printed at start is a regular task id — `ifed task status <id>` and
`ifed task logs <id>` work while the loop runs.

## Files

- `main.py` — the functional loss, the clipping aggregate, and the local training loop.
- `datasets.yaml` — Iris records for feeding real agents in the remote path.
- `pyproject.toml` — editor venv + dependency pins (checked against the server catalog).
