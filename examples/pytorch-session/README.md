# Manual Iterations

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Manual Iterations

`session.py` drives a federated plan one iteration at a time with `ifed.session()`. The task
carries no iteration count: the script's own loop is the schedule, and it reads how far the
aggregated weights moved after every step.

Same plan and same three concepts as [Script Submit](../pytorch-script/README.md) — the difference
is who owns the loop.

## What This Demonstrates

- **`ifed.session(plan, datastore)`** — a task with no iteration count, stepped by the client
- **`Session.step(state)`** — runs one prepare → federate → aggregate → finalize from `state`
- **Every state is readable** — the loop sees each state as it lands, so a stopping rule is code
- **`with session(...) as run`** — leaving the block stops the task; a session never ends on its own

## Three things to know

- **Every step says where it starts.** `step(state)` takes the starting state, so the loop reads
  and writes plain `ServerState` objects: pass back what the last step returned, or a state the
  script built or edited. `step(None)` passes no state and starts from what the task already holds
  — the plan's `init()` state before the first step, the last step's state after it.
- **The task waits between steps.** A client-driven task parks after each iteration, holds no
  agents while it waits, and has no idle timeout — only a hard 24-hour cap on the whole session.
  Leaving the `with` block stops it; a session left open keeps running remotely.
- **Every intermediate aggregate reaches the client.** That is the point of the mode and also its
  limit: there is no differential privacy and no secure aggregation on this path.

## Setup

```bash
uv sync
```

The first federated `ifed.session()` opens a Google device-flow prompt and caches the credentials
in `~/.ifed/credentials.json`, the same file the `ifed` CLI uses. A local run needs no credentials.

## Running

```bash
uv run python session.py local   # this process, over iris.parquet
uv run python session.py         # prod
uv run python session.py stgn
IFED_SERVER=stgn uv run python session.py
```

The loop is the schedule:

```python
with ifed.session(plan, datastore(target)) as run:
  state = None
  for _ in range(ITERATIONS):
    previous, state = state, run.step(state)
    delta = movement(previous, state)
```

`ITERATIONS` is two here to keep the example quick. `delta` is what a stopping rule would read:
`if delta < TOLERANCE: break` belongs in this loop, and nothing on the server needs to know it.

A state passed to `step()` is uploaded as that iteration's starting point, so an edit made in
place — `state.model_params["fc1.weight"] *= 0.5` — reaches the server. `run.iteration` is the
number of the last iteration that ran, and `run.result()` returns the last state without stepping
again. `run.history()` lists every iteration the driver recorded, oldest
first. A step that raises `ifed.TaskFailed` has consumed its iteration number; the next
`step()` continues from the state before it.

An iteration that takes too long is handled by its deadline: `step(timeout=600)` cancels the
iteration and raises `TimeoutError`. The session survives, the cancelled number is spent, and a
round that finished while the cancel was going out is returned instead of being thrown away.

```python
try:
  state = run.step(state, timeout=600)
except TimeoutError:
  pass                            # the session is alive; step() again for the next iteration
```

`step(state, cardinality=8)` overrides how many agents that one iteration asks for, so a loop can widen
the population as it converges.

## Checking the example still runs

`run.sh` passes the target to the script and reports the outcome. `session.py` raises on a failed
iteration, so a clean exit means every step finished and the states decoded:

```bash
./setup.sh              # download iris.parquet
./run.sh test           # LocalDatastore: this process, no server, no agents
./run.sh simulation     # local `ifed server` + two `ifed agent` processes, no cluster
./run.sh stgn           # a real server ('prod' or a base URL also work); needs credentials
```

`test` steps in this process: the same compile and the same prepare/train/aggregate/finalize loop,
run over `iris.parquet` — no driver, no assigner, no agent processes, and no iteration requests.

`simulation` is a real client-driven task: a real driver parking between iterations, a real
assigner, two real agents that train on `iris.parquet`, and every intermediate state downloaded
and decoded by the script.

A local target (`test`, `simulation`, `docker`) prefers this checkout over the published packages
and falls back when it has nothing built: `run.sh` installs from `engine/pytorch/python/dist` if
wheels are there, and uses `engine/pytorch/agent/build/native-libs` as the bridge if that directory
exists. A remote target always installs the published packages, so it exercises them the way a
consumer's install does.

## See also

- [Script Submit](../pytorch-script/README.md) — the same plan submitted as a task, not stepped.
- [Off-the-Shelf Encoder](../pytorch-text-session/README.md) — a session over text and a traced HF model.
- [Client-Side Optimizer](../pytorch-client-optimizer/README.md) — the same loop with the optimizer, and the weights, held here.
- [Client-driven tasks](../../docs/dev/client-driven-tasks.md) — the HTTP contract underneath.
- [PyTorch model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `source()`/`forward()`/`loss()`.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
