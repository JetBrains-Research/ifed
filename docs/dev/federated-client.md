# Federated client

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Federated client

The **client** (`ifed_client`) lets a researcher drive federated compute from an ordinary
local loop. It behaves like a Spark session: it decides at construction whether it talks to a
**server** (a running deployment) or runs a **simulation** (a real IFED stack it spins up
locally for test/dev), then exposes one surface either way.

The key idea: **there is no internal round or step.** One call to IFED is a single end-to-end
execution — prepare → collect → aggregate → central release — with IFED's own `iterations`
normally **1**. The optimization loop lives entirely in the researcher's process: they
`submit` a task, get the released result, do the optimizer/noise/accounting step locally, then
`submit` the next task. A session exists only to **reuse the compilation** across submits.

```python
model = ifed.FunctionalModel(loss_fn, params={...}, data=Iris, batch_size=32)

with ifed_client.Client(datasets="simulation.yaml") as client:   # simulation (no server)
    plan = client.compile(model, population="/hive", cardinality=2)   # compile + upload ONCE
    state = None
    for _ in range(rounds):
        result = plan.submit(state)          # ONE end-to-end task (iterationCount=1)
        state  = my_local_step(result)       # optimizer / noise — outside IFED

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
agent + pickled-server plan zips, and uploads them **once**. `CompiledPlan.submit(state=None)`
then creates one standard (`interactive=false`) `FederatedTask` with `iterationCount=iterations`
and `sourceState=state` (`None` runs the plan's `init`), polls it to completion, and downloads
+ decodes the released `FederatedTaskResult.targetState`. Each `submit` is a fresh task; only
the compiled/uploaded artifacts are reused.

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

## How opaque plugs in (future work, other repo)

```python
def clipped_grad(loss_fn, ctx, *, clipping_norm, normalize_by=None):
    model = ifed.FunctionalModel(loss_fn, params=..., data=_dataset_of(loss_fn))

    def aggregate(states: List[AgentState]) -> ClippedGrads:     # pickled, runs server-side
        clipped = [clip_to_norm(s.params, clipping_norm) for s in states]   # per-CLIENT clip
        return ClippedGrads(grads=tree_sum(clipped), count=len(states))     # sensitivity ≤ C

    plan = ctx.compile(model, aggregate=aggregate, ...)

    def grad_fn(p, cohort, *, state):                            # central-opaque call shape
        out = plan.submit(RoundInput(params=p))                  # one end-to-end task
        n = normalize_by or out.count
        return ClippedPytree(scale(out.grads, 1 / n), max_norm=clipping_norm / n), state

    return grad_fn, FixedClipState()
```

The researcher's loop — `grads, clip_state = grad_fn(params, cohort, state=clip_state)`
followed by local noise/optimizer/accounting — is byte-for-byte the central one.

## Limitations / follow-ups

- Each `submit` is a full task (workflow + artifact round-trips): seconds of overhead. Fine
  for model-scale rounds; batching iterations (`iterations>1`) amortizes it when a few IFED-side
  cycles per submit are acceptable.
- `submit` is synchronous (blocks until the task releases its result).
- `FunctionalModel` supports `Flow.Train` only (no eval flows — the forward output *is* the
  loss) and a single dataset class.
- Agent-side per-example computation beyond TorchScript (e.g. per-example clipping on-device)
  would need engine work; the current model keeps clipping server-side with the client as the
  privacy unit.
- The driver's interactive-task path (`submitRoundInput`/`getRound`/`completeTask`,
  `FederatedTaskWorkflow` round gating) predates this client and is **not used** by it — each
  submit is a plain batch task. It is a candidate for removal.

## See also

- [opaque.federated](opaque-federated.md) — the functional-DP consumer this client serves.
- [PyTorch engine](pytorch-engine.md) — compile pipeline, state formats, server bridge.
- [Artifact storage](artifact-storage.md) — signed upload/download the task I/O rides on.
