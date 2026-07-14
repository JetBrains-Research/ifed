# Functional Regression (Interactive Task)

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Functional Regression

The same Iris regression as [pytorch-regression](../pytorch-regression/README.md), driven
through the **interactive-task API**: the training loop runs in your process, and every
`run.iterate(ModelState(params)).result()` executes one federated round on the platform.

## What This Demonstrates

- **`ifed.FunctionalModel`** — a jit-compatible `FederatedModel` constructed from a
  functional loss (`loss(params, data)`) with explicit parameters; agents run standard
  FedSGD gradients through the compiled TorchScript plan.
- **One compiled PyTorch plan** — `ifed_client.pytorch.compile` packages the model and the
  default server callbacks independently of any population or transport.
- **One declarative interactive task** — `Task` combines that plan with the native
  `Population` and `ComputationPolicy`. `Client.create_task` registers a waiting task; it
  does not run a callback or start an iteration.
- **The interactive loop** — every locally owned parameter state is wrapped in `ModelState`,
  passed to `iterate`, and updated with an ordinary local SGD step after the summed gradient
  result returns.

## Run it

Local simulation (a real local IFED stack with two split Iris agents):

```bash
# Run from this example directory. With neither --endpoint nor IFED_SERVER,
# Client discovers simulation.yaml automatically.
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

`run.task_id` printed at start is a regular task id — `ifed task status <id>` and
`ifed task logs <id>` work while the loop runs.

## Files

- `main.py` — the functional loss, task declaration, and local SGD loop.
- `simulation.yaml` — the automatically discovered local agent topology and Iris data.
- `datasets.yaml` — Iris records for feeding real agents in the remote path.
- `pyproject.toml` — editor venv + dependency pins (checked against the server catalog).
