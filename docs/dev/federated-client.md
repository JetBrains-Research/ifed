# Federated client

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Federated client

The **client** (`ifed_client`) lets a researcher drive federated compute from an ordinary
local loop. It behaves like a Spark session: it decides at construction whether it talks to a
**server** (a running deployment) or runs a **simulation** (a real IFED stack it spins up
locally for test/dev), then exposes one surface either way.

The key idea: **the optimization loop lives in the researcher's process**; IFED executes one
federated cycle — prepare → collect → aggregate → central release — per request. The session
exists to **reuse the compilation** across requests. Two request shapes share one compiled plan:

- **`submit`** — one standalone end-to-end task per call (`iterationCount=1`). Simplest; every
  call is independent.
- **`open` → `Run.next`** — ONE long-lived *interactive* task whose iterations the caller
  drives one at a time. Use this for multi-round loops: all rounds share a task id, so
  agent-side **assign-separation spans the whole run** (the seam a min-separation cohort
  sampler needs) and per-round task-creation overhead disappears.

```python
model = ifed.FunctionalModel(loss_fn, params={...}, data=Iris, batch_size=32)

with ifed_client.Client() as client:                              # discovers simulation.yaml (no server)
    plan = client.compile(model, population="/hive", cardinality=2)   # compile + upload ONCE

    result = plan.submit(state)              # ONE end-to-end task (iterationCount=1)

    with plan.open(rounds=60, separation=3) as run:   # ONE interactive task
        state = None
        for _ in range(60):
            result = run.next(state)         # one federated iteration
            state  = my_local_step(result)   # optimizer / noise — outside IFED

client = ifed_client.Client(server="http://host:15004")           # deployment, same surface
```

The motivating consumer is a functional-DP library (opaque): agents compute standard
gradients on private data, **per-client clipping happens in the server-side aggregate**
(the privacy unit is the client), and the noise/optimizer/accountant chain runs in the
researcher's process against the clipped, bounded-sensitivity sum. Nothing in IFED is
DP-specific; the clipping arrives as a submitted callback. See
[opaque.federated](opaque-federated.md).

## The pieces

### 1. `ifed.FunctionalModel` — a jit-compatible model from a functional loss

Agents execute TorchScript through the C++ bridge — arbitrary Python cannot run at federate
time. `FunctionalModel` closes the gap by *generating* a plan from a functional loss with
explicit parameters:

```python
def loss_fn(params: Dict[str, Tensor], data: Dict[str, Tensor]) -> Tensor:
    pred = data["sepal_length"].unsqueeze(1) @ params["w"] + params["b"]
    return ((pred.squeeze(-1) - data["sepal_width"]) ** 2).mean()

model = ifed.FunctionalModel(
    loss_fn,
    params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},   # names/shapes/dtypes template
    data=Iris,
    flow=ifed.Flow.Train(optimizer=None),                   # default: FedSGD → gradients
    batch_size=32,
)
```

The generated model uses the **forward-is-loss** trick: `forward(data)` rebuilds
`params = {"w": self.w, ...}` from its registered parameters and returns `loss_fn(params,
data)`; the `loss(output, data)` method is the identity, so the C++ contract (forward → loss
→ backward) is satisfied with the output *being* the loss. With FedSGD
(`Flow.Train(optimizer=None)`) gradients accumulate over the local data and `dump()` returns
them — the existing engine, unchanged. Implementation:
`engine/pytorch/python/sdk/src/ifed/functional.py`.

### 2. Pickled server plans — `callbacks.pkl`

Server-side phases run real Python (embedded CPython in the executor's sandboxed worker), so
the four lifecycle callbacks are submitted as **cloudpickled objects** instead of `.py`
sources. A pickled server plan is a zip of:

- `callbacks.pkl` — cloudpickled `{"init", "prepare", "aggregate", "finalize"}`
- `env/pyproject.toml` — drives the per-task executor venv (must resolve against the
  deployment's package catalog; `cloudpickle` ships with `ifed-server`)

`ifed_server.phases.run_phase` detects `callbacks.pkl` and dispatches to the pickled
callbacks; the `.py` module path is untouched, and so is the executor/sandbox that unpacks
the zip (`PytorchServerPlanBundle.load` only requires `env/pyproject.toml` and copies the
rest of the zip into the plan dir). State files in pickled mode:

| State | Format | Read by |
|---|---|---|
| server / inter / aggr / source state / result | `IFCP` magic + cloudpickle | Python only |
| agent state (prepare output) | `IFED` magic + torch pickle | C++ bridge |
| agent result (federate output) | `IFED` magic + torch pickle | written by C++, read by Python |

torch's pickler cannot type empty containers, so the agent-bound state must use non-empty
placeholders (e.g. `MetricsBundle(scalars={"_": 0.0}, histograms={"_": [0.0]})`); the error
message says exactly this. NamedTuple states are re-typed against the callbacks' type hints
on load, which is also how the client knows the result class: `finalize`'s return annotation.

**Trust model.** Unpickling `callbacks.pkl` executes task-owner code — the same principal and
sandbox boundary as importing a task owner's plan `.py` today. Version skew matters: the
client's Python/cloudpickle/torch should match the executor venv (classes travel by value;
`ifed-client` registers its modules with `cloudpickle.register_pickle_by_value` so nothing
references packages the executor doesn't have).

### 3. The session — `compile` once, `submit` each task

`Client` picks its mode from `server=` (or the `IFED_SERVER` env var):

- **server** → connect a driver HTTP client to the deployment. `datasets=` is rejected (the
  deployment's agents hold their own data).
- **simulation** (no server) → needs `datasets=`. On first `compile`, the client writes a
  `simulation.yaml` from the spec and launches a real local stack via `ifed server --agents
  <simulation.yaml> --port 0` (see [Simulation](#simulation)), then connects to its port.
  `Client.close()` tears the process down.

`client.compile(model, population=, cardinality=, iterations=1, init/prepare/aggregate/
finalize=, requirements=, extra_requirements=) -> CompiledPlan` compiles the model, builds the
agent + pickled-server plan zips, and uploads them **once**. `cardinality` may be omitted at
compile time and supplied per `open` (`submit` requires it). `CompiledPlan.submit(state=None)`
then creates one standard (`interactive=false`) `FederatedTask` with `iterationCount=iterations`
and `sourceState=state` (`None` runs the plan's `init`), polls it to completion, and downloads
+ decodes the released `FederatedTaskResult.targetState`. Each `submit` is a fresh task; only
the compiled/uploaded artifacts are reused.

In simulation mode the local stack is sized by `Client(agents=N)` (default: the compile-time
cardinality, else 2) — decoupled from cohort cardinality so a plan compiled without one can
still boot the simulation.

### 4. Iterable runs — `plan.open` / `Run.next`

`plan.open(*, rounds, cardinality=None, separation=0, round_input_timeout=3600, population=None,
poll_interval=None, iteration_timeout=None) -> Run` creates ONE **interactive** `FederatedTask`
(`iterationCount=rounds`, `roundInputTimeoutSeconds=round_input_timeout`,
`assignSeparation.iterationDelta=separation`). Each `Run.next(state=None)` then drives one
iteration:

- **Round input**: `state` is uploaded and becomes the iteration's `sourceState`
  (`POST /driver/v1/tasks/{id}/rounds`); `state=None` is only valid on the first round and
  runs the compiled `init` instead (`useInit`). Iterations are 1-based and strictly
  sequential — the workflow gates iteration *i* on round input *i*.
- **Result**: `next` polls `GET .../rounds/{i}` until ready, downloads and decodes the
  iteration's finalized state (same result type as `submit`).
- **Errors**: a task `error` (including the platform's `RoundInputTimeout` for abandoned
  runs) or `cancelled` raises `DriverError` and finishes the run; a client-side poll
  deadline raises `IterationTimeoutError` and leaves the run open (`complete()`/`cancel()`
  still work).
- **Finish**: after `rounds` calls the workflow's own loop ends and the run finishes by
  itself — no `:complete` round-trip. `complete()` stops earlier (the task finishes with the
  last state); `cancel()` aborts. As a context manager the run completes on clean exit and
  cancels on exception. `Client.close()` sweeps still-open runs (complete if any round ran,
  else cancel).

**Why one task instead of N submits:** agent-side assign-separation history is scoped per
task id (`TaskHistory.findIteration`), so only a shared task makes
`separation` mean "an agent that served round *r* sits out until round *r + separation + 1*"
across a whole training run. That property is what `opaque.federated`'s min-separation cohort
sampler compiles onto; see [opaque.federated](opaque-federated.md). One task also gives the
run a single status/error-stats/TUI identity and skips per-round workflow creation.

Datasets travel in the ifed dataset-spec vocabulary (`DatasetYamlSpec`): `datasets=` accepts a
YAML path (`simulation.yaml` agent-group form, or a flat `datasets.yaml` list of dataset specs,
wrapped into one group split across `cardinality` agents) or the equivalent Python list. The
client only *shapes* the spec into `simulation.yaml`; the launched stack loads every format
(`values`/`parquet`/`safetensors`/`ifed`/`url`) Kotlin-side via `AgentHiveControl`.

Implementation: `engine/pytorch/python/client/src/ifed_client/` (`client.py`, `_simulator.py`,
`_datasets.py`, `_bundle.py`). Example:
[examples/functional-regression](../../examples/functional-regression/README.md).

## Simulation

`ifed server --agents <simulation.yaml>` boots the full IFED stack (driver + assigner +
executor + agents + Temporal + sandbox) in one process and serves the same driver HTTP API a
deployment does — Spark's `local` master running the real engine locally. Without `--agents`,
`ifed server` starts agent-less and cannot run tasks. The simulation path exercises the real
executor/sandbox and native agent training, so a task that works in simulation works against a
deployment. It requires the IFED tool JAR (`./gradlew :tool:shadowJar` →
`tool/build/libs/tool-*-all.jar`; the client finds it via `jar=`/`IFED_JAR`/`PATH`) and `uv`
(the Simulator provisions its own executor venv).

## How opaque plugs in (`opaque-federated`, other repo)

```python
def clipped_grad(loss_fn, client, *, clipping_norm, params, data=None, ...):
    model = ifed.FunctionalModel(loss_fn, params=params, data=data or _dataset_of(loss_fn))
    plan = client.compile(model, aggregate=make_clipping_aggregate(clipping_norm))  # EAGER

    def grad_fn(p, cohort, *, state):                 # central-opaque call shape
        run = ...                                     # first call: plan.open(rounds=cohort.rounds,
                                                      #   cardinality=cohort.size,
                                                      #   separation=cohort.separation, ...)
        out = run.next(RoundInput(params=p))          # ← one federated ITERATION
        k = cohort.size                               # exact-cardinality cohort
        return clipped(scale(out.grads, 1 / k), max_norm=clipping_norm / k), state

    return grad_fn, FixedClipState()
```

The pickled `aggregate` clips each **client's** contribution to `clipping_norm` before
summing (sensitivity ≤ C); the cohorts come from `fed.DataLoader(population,
batch_sampler=fed.MinSepSampler(...), rounds=N)`, whose min-separation compiles to this
run's `separation`. The researcher's loop — `grads, clip_state = grad_fn(params, cohort,
state=clip_state)` followed by local noise/optimizer/accounting — is byte-for-byte the
central one. Design rationale: [opaque.federated](opaque-federated.md).

## Limitations / follow-ups

- Each `submit` is a full task (workflow + artifact round-trips): seconds of overhead.
  Multi-round loops should use `open`/`Run.next`, which creates the workflow once.
- `submit` and `Run.next` are synchronous (block until the result releases).
- `Run` rounds are strictly sequential (no pipelining) and cohort cardinality is fixed for a
  run's lifetime — per-round cardinality would have to ride the round input (future work).
- A failed iteration fails the whole run (fresh task on restart; separation history does not
  carry over). Client re-submission of a failed round and in-task retry are follow-ups.
- There is no `Run` re-attach after a client restart yet; the platform's
  `roundInputTimeoutSeconds` bounds how long an abandoned run lingers.
- `FunctionalModel` supports `Flow.Train` only (no eval flows — the forward output *is* the
  loss) and a single dataset class.
- Agent-side per-example computation beyond TorchScript (e.g. per-example clipping on-device)
  would need engine work; the current model keeps clipping server-side with the client as the
  privacy unit.

## See also

- [opaque.federated](opaque-federated.md) — the functional-DP consumer this client serves.
- [PyTorch engine](pytorch-engine.md) — compile pipeline, state formats, server bridge.
- [Artifact storage](artifact-storage.md) — signed upload/download the task I/O rides on.
