# Unbounded Interactive Task (train-until-converged)

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Interactive Unbounded

The [functional-regression](../functional-regression/README.md) loop with one change: the
task is **unbounded**. Instead of `iterations=30`, the task is created with
`iterations=None`, and the local loop keeps running federated rounds until the loss stops
improving — then finishes the task explicitly.

## What This Demonstrates

- **`Task(iterations=None, interactive=True)`** — an open-ended interactive task. There is
  no fixed round count and no "iteration 7/30" progress; each
  `run.iterate(state).result()` is one more federated round, and the task lives until you
  end it. Only interactive tasks may be unbounded.
- **`idle_deadline`** — the guard that makes unbounded safe. If the researcher's loop
  stalls and stops submitting round input for longer than `idle_deadline` seconds, the
  platform fails the task on its own rather than pinning agents indefinitely. Time spent
  *inside* a round doesn't count against it — only the gap between rounds.
- **`run.complete()`** (here via `with run:`) — the explicit terminal transition. It drains
  any in-flight round and moves the task to `SUCCEEDED`. Using the `Run` as a context
  manager completes it on a clean exit and cancels it if the loop raises, so an unbounded
  task never leaks.

## Run it

Explicit local simulation (a real local IFED stack with two split Iris agents whose
endpoint is passed to an ordinary `Client`):

```bash
uv sync
uv run python main.py                    # Simulation yields a URL for Client(server=...)
```

Supervised by `ifed run` (the runner discovers `simulation.yaml`, owns the stack and task):

```bash
ifed run main.py --                      # forward flags after `--`, e.g. `-- --tol 1e-6`
```

Against a live stack:

```bash
docker-compose up --build                        # from the repo root
ifed data store --spec datasets.yaml             # feed each agent
uv run python main.py --endpoint http://localhost:55004 --population /hive
```

## Flags

- `--tol` — stop once the loss improves by less than this between rounds (default `1e-5`).
- `--max-rounds` — safety cap so a non-converging run still terminates (default `500`).
- `--idle-deadline` — seconds the platform waits between rounds before failing the task
  (default `120`).

## Files

- `main.py` — the functional loss, the unbounded task declaration, and the
  train-until-converged loop.
- `simulation.yaml` — the local agent topology + Iris data discovered by `ifed run`.
- `datasets.yaml` — Iris records for feeding real agents in the remote path.
- `pyproject.toml` — editor venv + dependency pins.
