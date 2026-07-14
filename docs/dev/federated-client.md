# Federated client

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Federated client

The `ifed` SDK lets a researcher drive federated compute from an ordinary local
loop. As of SDK **4.0**, the lifecycle is explicit and researcher-owned:
`ifed.Client` is **endpoint-only** — it always talks to a running deployment —
and a local IFED stack is stood up explicitly through the typed
`ifed.Simulation(...)` context manager, never implicitly by `Client`.

The key idea: **the optimization loop lives in the researcher's process**; IFED executes one
federated cycle — prepare → collect → aggregate → central release — per request.
PyTorch compilation is reusable and independent of task policy. A native task
then declares population, restrictions, iteration limit (finite **or unbounded**),
and mode.

```python
model = ifed.FunctionalModel(loss=loss_fn, params={...}, data=Iris, batch_size=32)
plan = ifed.pytorch.compile(model)
task = ifed.Task(
    plan=plan,
    population=ifed.Population(name="/hive", cardinality=2),
    policy=ifed.ComputationPolicy(
        assign_separation=ifed.AssignSeparationPolicy(iteration_delta=3),
    ),
    iterations=60,               # or None for an unbounded interactive task
    interactive=True,
)

# A deployment (or an ifed run-injected endpoint):
with ifed.Client(server="http://host:15004") as client:
    run = client.create_task(task)                     # registration only
    for _ in range(60):
        result = run.iterate(ifed.ModelState(params)).result()
        params = my_local_step(result)                 # optimizer / noise — outside IFED

# The same surface over an explicit local simulation:
with ifed.Simulation([ifed.AgentGroup([iris], instances=2, split=True)]) as sim:
    client = sim.client()                              # a real IFED stack, no services
    run = client.create_task(task)
    ...
```

`Client(server=…)` with no reachable endpoint — and `Client()` with no `server=`
and no `IFED_SERVER` — raises `ifed.ConfigurationError` rather than silently
starting anything. `Client.close()` is **transport-only** in 4.0: it releases the
HTTP session and does not complete or cancel any task (lifecycle is explicit via
`run.complete()`/`run.cancel()`).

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
executed. `Client.create_task` generates the task id client-side (`task-<uuid>`) and
creates the workflow idempotently — re-issuing the same id returns the existing task's
status rather than starting a second one. Each `Run.iterate` explicitly drives one
federated iteration and returns a recoverable `RoundHandle`:

- `run.iterate()` is permitted only for iteration 1. It selects the plan's
  `init` state and starts a real round.
- `run.iterate(server_state)` uploads a caller-owned state and uses it as that
  iteration's `sourceState`. It is valid for iteration 1 when the caller owns
  the initial state, and required after the first iteration.
- **One round outstanding at a time.** Submitting a second round while one is still
  pending raises `RoundInProgressError` (HTTP 409); the driver rejects it at the
  workflow's update validator, so the guarantee holds even across a client restart.
- `handle.result(timeout=...)` polls `GET .../rounds/{i}`, decodes the final
  state, and raises `DriverError` for driver failure or cancellation. A
  client-side `IterationTimeoutError` leaves the same handle usable; an expired
  round result (past its retention window) surfaces as `RoundResultExpiredError`
  (HTTP 410).
- **Finishing.** A finite task completes naturally after `Task.iterations` rounds.
  `run.complete()` finishes it early — it is idempotent and drains an accepted
  in-flight round before moving to `SUCCEEDED`. `run.cancel()` aborts it. For an
  **unbounded** task (`iterations=None`) `complete()` is the *only* natural end,
  so treat it as mandatory; using the `Run` as a context manager
  (`with client.create_task(task) as run:`) completes on a clean exit and cancels
  on an exception, so an unbounded task never leaks.

**Unbounded tasks and the idle deadline.** `iterations=None` (valid only for
interactive tasks) is an open-ended task with no round count and no percentage
progress. Its safety valve is `Task.idle_deadline` (seconds): the platform fails the
task if the researcher's loop stops submitting round input for longer than that,
counting only the gaps *between* rounds, not time spent inside one. An exceeded idle
deadline surfaces as `IdleDeadlineExceededError` / the `IDLE_DEADLINE_EXCEEDED` task
state. See [examples/interactive-unbounded](../../examples/interactive-unbounded/README.md).

**Why one task instead of N separate tasks:** agent-side assign-separation history is scoped per
task id (`TaskHistory.findIteration`), so only a shared task makes
`separation` mean "an agent that served round *r* sits out until round *r + separation + 1*"
across a whole training run. That property is what `opaque.federated`'s min-separation cohort
sampler compiles onto; see [opaque.federated](opaque-federated.md). One task also gives the
run a single status/error-stats/TUI identity and skips per-round workflow creation.

Implementation: `engine/pytorch/python/sdk/src/ifed/` (`client.py`,
`pytorch.py`, `task.py`, `simulation.py`, and private transport/reporting helpers). Example:
[examples/functional-regression](../../examples/functional-regression/README.md).

## Simulation

`ifed server --agents <simulation.yaml>` boots the full IFED stack (driver + assigner +
executor + agents + Temporal + sandbox) in one process and serves the same driver HTTP API a
deployment does — Spark's `local` master running the real engine locally. Without `--agents`,
`ifed server` starts agent-less and cannot run tasks. The simulation path exercises the real
executor/sandbox and native agent training, so a task that works in simulation works against a
deployment.

In 4.0 the SDK drives that stack through the **typed `ifed.Simulation`** context manager
instead of an implicit `Client()` fallback:

```python
iris = ifed.InlineRecords("Iris", schema, rows)         # or LocalData / UrlData
with ifed.Simulation([ifed.AgentGroup([iris], instances=2, split=True)]) as sim:
    client = sim.client()                               # endpoint-bound Client, multiple OK
    ...
```

`Simulation` writes a temporary `simulation.yaml` from the typed groups (independent of any
user YAML), starts the stack, and on exit cancels any unfinished tasks, stops the server, and
deletes the temp files — in that order. Sources map 1:1 onto the simulation-YAML dataset
vocabulary: `InlineRecords(name, schema, rows)`, `LocalData(name, path, format=…)`,
`UrlData(name, url, …)`; paths are frozen at construction. Constructing a `Simulation` while
running under `ifed run` raises `ConfigurationError` (the runner owns the endpoint).

**Where the JAR comes from.** The Simulator needs the tool fat JAR. It is distributed as the
optional companion wheel **`ifed-tool-jar`**, pulled in by `pip install ifed-sdk[simulation]`;
the SDK resolves it via `importlib.resources`. Resolution order:
`ifed-tool-jar` wheel → `IFED_JAR` env (dev/ops escape hatch) → a `tool/build/libs/tool-*-all.jar`
found by walking up from a dev checkout → an `ifed` launcher on `PATH`. When none is found the
error says exactly how to fix it. `uv` is still required (the Simulator provisions its own
executor venv).

## Driver lifecycle (task states, acknowledged rounds, durable results)

The driver workflow (`FederatedTaskWorkflow`) exposes an explicit lifecycle the SDK maps onto:

- **Task states.** `FederatedTaskStatus.state` is a `TaskState`:
  `STARTING → WAITING_FOR_ROUND_INPUT → RUNNING → COMPLETING → SUCCEEDED`, plus the terminal
  `FAILED`, `CANCELLED`, and `IDLE_DEADLINE_EXCEEDED`. Progress fields
  (`totalIterations`, `percentage`) are **nullable** — unbounded tasks report neither.
- **Acknowledged round I/O.** Round submission and completion are Temporal **Updates** (not
  fire-and-forget signals): the workflow's update validator accepts or rejects synchronously,
  so a duplicate/out-of-order/second-outstanding submission is refused deterministically and
  surfaced to the SDK as a typed error. (Deprecated signal handlers remain for one release for
  in-flight workflows and 3.2.0 clients.)
- **Durable round manifests.** Round results are written to artifact storage as
  `tasks/<id>/rounds/<n>.json` by a driver-queue `RoundCatalogActivity`, not accumulated in
  workflow memory. `GET .../rounds/{n}` reads the manifest; a result older than the retention
  window (`roundRetentionDays`, default 7) returns HTTP 410 → `RoundResultExpiredError`.
- **Open-ended execution.** Unbounded tasks omit the 24 h execution timeout and the workflow
  continues-as-new at round boundaries (when Temporal suggests it or history grows large),
  carrying its rollover state across the boundary. Pre-rollover round results stay fetchable
  because they live in the manifest, not the workflow.

## `ifed run` — the multi-task supervisor

`ifed run [flags] <script> -- [script-args]` wraps a Python script that creates one or more
IFED tasks, resolves a single target for it, and owns every task the script reports for the
script's lifetime. The target is exactly one of `--server <url|alias>`, `--simulate
<simulation.yaml>`, or the nearest `simulation.yaml` discovered upward from the script to the
git root; the resolved endpoint is injected as `IFED_SERVER` (a pre-existing `IFED_SERVER` is
never inherited). See the task-writer guide: [ifed run](../tasks/ifed-run.md).

The runner and the SDK also speak an **acknowledged reporting protocol** over a loopback
capability socket (`IFED_RUN_REPORT` + a one-time `IFED_RUN_TOKEN`, `IFED_RUN_ACTIVE=1`).
The SDK connects once, authenticates, and reports each task/round lifecycle event; the runner
ACKs (or NACKs, e.g. on an endpoint mismatch) so the supervisor's view of "which tasks are
mine and where are they" is exact. Frames are length-prefixed UTF-8 JSON (64 KiB cap) with a
monotonic `seq` + UUID `eventId`; duplicate ids replay the original ACK. Absent those env
vars every reporting call is a no-op, so a script runs identically under plain `python` and
under `ifed run`. Implementation: `tool/RunReportingServer.kt` ↔
`engine/pytorch/python/sdk/src/ifed/_reporting.py`; endpoint identity is normalized
identically on both sides (`tool/EndpointIdentity.kt` ↔ `ifed/_endpoint.py`).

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
- `Run` rounds are strictly sequential — one outstanding at a time (enforced by the update
  validator, `RoundInProgressError`) — and cohort cardinality is fixed for a run's lifetime;
  per-round cardinality would have to ride the round input (future work).
- A failed iteration fails the whole run (fresh task on restart; separation history does not
  carry over). Client re-submission of a failed round and in-task retry are follow-ups.
- There is no `Run` re-attach after a client restart yet. `roundInputTimeoutSeconds` bounds a
  per-round wait; `Task.idle_deadline` bounds the between-rounds gap for unbounded tasks so an
  abandoned open-ended task fails on its own rather than lingering.
- Round results are retained for `roundRetentionDays` (default 7); physical deletion past that
  window is delegated to storage-lifecycle config, with `expiresAt` + HTTP 410 as the
  authoritative in-band signal (no dedicated reaper).
- `FunctionalModel` supports `Flow.Train` only (no eval flows — the forward output *is* the
  loss) and a single dataset class.
- Agent-side per-example computation beyond TorchScript (e.g. per-example clipping on-device)
  would need engine work; the current model keeps clipping server-side with the client as the
  privacy unit.

## See also

- [opaque.federated](opaque-federated.md) — the functional-DP consumer this client serves.
- [PyTorch engine](pytorch-engine.md) — compile pipeline, state formats, server bridge.
- [Artifact storage](artifact-storage.md) — signed upload/download the task I/O rides on.
