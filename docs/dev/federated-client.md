# Federated client

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Federated client

The `ifed` SDK lets a researcher drive federated compute from an ordinary local
loop. `ifed.Client` decides at construction whether it talks to a **server** (a
running deployment) or runs a **simulation** (a real IFED stack it spins up
locally for test/dev), then exposes one surface either way.

The key idea: **the optimization loop lives in the researcher's process**; IFED executes one
federated cycle — prepare → collect → aggregate → central release — per request.
PyTorch compilation is reusable and independent of task policy. A native task
then declares population, restrictions, iteration limit, and mode.

```python
model = ifed.FunctionalModel(loss=loss_fn, params={...}, data=Iris, batch_size=32)
plan = ifed.pytorch.compile(model)
task = ifed.Task(
    plan=plan,
    population=ifed.Population(name="/hive", cardinality=2),
    policy=ifed.ComputationPolicy(
        assign_separation=ifed.AssignSeparationPolicy(iteration_delta=3),
    ),
    iterations=60,
    interactive=True,
)

with ifed.Client() as client:                         # discovers simulation.yaml (no server)
    run = client.create_task(task)                     # registration only
    for _ in range(60):
        result = run.iterate(ifed.ModelState(params)).result()
        params = my_local_step(result)                 # optimizer / noise — outside IFED

client = ifed.Client(server="http://host:15004")      # deployment, same surface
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
client's Python/cloudpickle/torch should match the executor venv. The SDK bundles
its default callback and state definitions by value, so executor environments do
not need client transport or simulation modules.

### 3. Compilation and task registration

`ifed.pytorch.compile(model, init=..., prepare=..., aggregate=..., finalize=...)`
builds agent and pickled-server artifacts. It knows the model and dataset schema;
it deliberately does not know the target population or execution policy.

`ifed.Task` combines that compiled plan with native `Population`,
`ComputationPolicy`, iteration limit, and mode. `Client.create_task(task)` uploads
the plan once per client and registers the driver task. A non-interactive task
begins immediately and returns an `Execution` whose `result()` awaits the final
state. Omit `Task.initial_state` to use the plan's initializer; provide a state to
use it as the first iteration's source state.

### 4. Interactive runs — `Task` / `Run.iterate`

An interactive task is waiting after `Client.create_task(task)`: no callback has
executed. Each `Run.iterate` explicitly drives one federated iteration and returns
a recoverable `RoundHandle`:

- `run.iterate()` is permitted only for iteration 1. It selects the plan's
  `init` state and starts a real round.
- `run.iterate(server_state)` uploads a caller-owned state and uses it as that
  iteration's `sourceState`. It is valid for iteration 1 when the caller owns
  the initial state, and required after the first iteration.
- `handle.result(timeout=...)` polls `GET .../rounds/{i}`, decodes the final
  state, and raises `DriverError` for driver failure or cancellation. A
  client-side `IterationTimeoutError` leaves the same handle usable.
- After `Task.iterations` rounds, the task completes naturally. `complete()`
  stops it early and `cancel()` aborts it; closing a client settles registered
  runs in the same way.

**Why one task instead of N separate tasks:** agent-side assign-separation history is scoped per
task id (`TaskHistory.findIteration`), so only a shared task makes
`separation` mean "an agent that served round *r* sits out until round *r + separation + 1*"
across a whole training run. That property is what `opaque.federated`'s min-separation cohort
sampler compiles onto; see [opaque.federated](opaque-federated.md). One task also gives the
run a single status/error-stats/TUI identity and skips per-round workflow creation.

Without `server=` or `IFED_SERVER`, `Client` discovers `simulation.yaml` in its
starting directory. `datasets=` remains an explicit compatibility override for
constructing a temporary simulation topology. The launched stack loads every
dataset form (`values`/`parquet`/`safetensors`/`ifed`/`url`) Kotlin-side via
`AgentHiveControl`.

Implementation: `engine/pytorch/python/sdk/src/ifed/` (`client.py`,
`pytorch.py`, `task.py`, and private transport/simulation helpers). Example:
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
    model = ifed.FunctionalModel(loss=loss_fn, params=params, data=data or _dataset_of(loss_fn))
    plan = ifed.pytorch.compile(model, aggregate=make_clipping_aggregate(clipping_norm))

    def grad_fn(p, cohort, *, state):                 # central-opaque call shape
        run = ...                                     # first call: client.create_task(ifed.Task(
                                                      #   plan, Population(cohort.population.name,
                                                      #   cohort.size), policy=..., iterations=cohort.rounds))
        out = run.iterate(ifed.ModelState(params=p)).result()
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

- Task registration and round submission are separate operations. `RoundHandle.result()`
  is the explicit blocking operation.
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
