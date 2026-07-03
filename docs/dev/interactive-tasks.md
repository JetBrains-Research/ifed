# Interactive tasks

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Interactive tasks

An **interactive task** is a federated task whose iterations are driven one at a time by an
external client instead of running fire-and-forget: the client submits each round's input,
the platform runs one full prepare → federate → aggregate → finalize cycle, and the client
downloads the finalized result before deciding on the next round. The client keeps its own
training loop — and everything it wants to keep local (noise injection, optimizer state,
privacy accounting) — while the data-touching computation is federated.

The motivating consumer is a functional-DP library (opaque): agents compute standard
gradients on private data, **per-client clipping happens in the server-side aggregate**
(DP-FedAvg style, the privacy unit is the client), and the noise/optimizer/accountant chain
runs in the researcher's process against the clipped, bounded-sensitivity sum. Nothing in
IFED is DP-specific; the clipping arrives as a submitted callback.

## The three pieces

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
`params = {"w": self.w, ...}` from its registered parameters and returns
`loss_fn(params, data)`; the `loss(output, data)` method is the identity, so the C++
contract (forward → loss → backward) is satisfied with the output *being* the loss. With
FedSGD (`Flow.Train(optimizer=None)`) gradients accumulate over the local data and `dump()`
returns them — the existing engine, unchanged.

Constraints (inherited from `torch.jit.script` + source generation): `loss_fn` and the
`data` Dataset class must be top-level, source-available, TorchScript-subset definitions
with annotations; param keys must be plain identifiers; the loss reduction (`mean` vs
`sum` over the local batch) is part of the caller's contract — it sets the gradient scale
the aggregate sees. Implementation: `engine/pytorch/python/sdk/src/ifed/functional.py`.

### 2. Pickled server plans — `callbacks.pkl`

Server-side phases already run real Python (embedded CPython in the executor's sandboxed
worker), so the four lifecycle callbacks can be submitted as **cloudpickled objects**
instead of `.py` sources. A pickled server plan is a zip of:

- `callbacks.pkl` — cloudpickled `{"init", "prepare", "aggregate", "finalize"}`
- `env/pyproject.toml` — drives the per-task executor venv (must resolve against the
  deployment's package catalog; `cloudpickle` itself ships with `ifed-server`)

`ifed_server.phases.run_phase` detects `callbacks.pkl` and dispatches to the pickled
callbacks; the `.py` module path is untouched. State files in pickled mode (cloudpickled
classes have no importable source, so the `torch.jit` `_StateWrapper` route is unavailable):

| State | Format | Read by |
|---|---|---|
| server / inter / aggr / round input / round result | `IFCP` magic + cloudpickle | Python only |
| agent state (prepare output) | `IFED` magic + torch pickle | C++ bridge |
| agent result (federate output) | `IFED` magic + torch pickle | written by C++, read by Python |

torch's pickler cannot type empty containers, so the agent-bound state must use non-empty
placeholders (e.g. `MetricsBundle(scalars={"_": 0.0}, histograms={"_": [0.0]})`); the
error message says exactly this. NamedTuple states are re-typed against the callbacks'
type hints on load (`_reconstruct_state`), which is also how the client knows the result
class: `finalize`'s return annotation.

**Trust model.** Unpickling `callbacks.pkl` executes task-owner code — the same principal
and the same sandbox boundary as importing a task owner's plan `.py` today. State pickles
never cross that boundary except to the task owner's own client, which already trusts the
deployment it drives. Version skew matters: the client's Python/cloudpickle/torch should
match the executor venv (the classes travel by value; `ifed-client` registers its modules
with `cloudpickle.register_pickle_by_value` so nothing references packages the executor
doesn't have).

### 3. The interactive loop — driver + `ifed-client`

`FederatedTask` gains `interactive: Boolean` and `roundInputTimeoutSeconds`. When
interactive, `FederatedTaskWorkflow` gates **every** iteration (including the first) on a
client round input and records each iteration's finalized state:

| Member | Kind | Purpose |
|---|---|---|
| `submitRoundInput(RoundInput)` | signal | Input for iteration *i*: an uploaded artifact ref, or `useInit=true` (iteration 1) to run the plan's `init`. First write wins; duplicates are ignored. |
| `completeTask()` | signal | No more rounds; finish with the last iteration's state. |
| `getRound(iteration)` | query | The iteration's finalized result ref, once ready. |

If no input arrives within `roundInputTimeout`, the workflow fails with
`RoundInputTimeout` — abandoned clients cannot leak running tasks.
`FederatedIterationWorkflow`, the assigner, and the whole agent flow are untouched: the
round input simply becomes the iteration's `sourceState`.

Driver HTTP (mirrored in `DriverApi`/`DriverClient`; non-interactive providers inherit
default-throwing implementations):

- `POST /driver/v1/tasks/{id}/rounds` — body `RoundInputRequest(iteration, path, checksum, useInit)`
- `GET  /driver/v1/tasks/{id}/rounds/{n}` — `RoundStatusResponse`; result signed via `storage.readAccess`
- `POST /driver/v1/tasks/{id}:complete`

The Python client (`engine/pytorch/python/client`, package `ifed_client`) wraps the whole
flow in the `ifed task` vocabulary:

```python
client = ifed_client.Client("http://localhost:55004")
task = client.create_task(
    model, population="/hive", cardinality=2, iterations=1000,
    aggregate=my_aggregate,            # any omitted callback gets a default:
)                                      # broadcast params / sum grads / identity
state = task.run_iteration(state)      # None on iteration 1 → pickled init runs
handle = task.submit_iteration(state)  # non-blocking: .result(timeout), .status(), .done()
task.status(); task.complete(); task.cancel(); task.task_id   # `ifed task status <id>` works
```

`ifed_client.LocalClient(datasets=[...])` exposes the identical surface in-process — real
compile, real cloudpickle round-trips, real native training via the player machinery — for
debugging task functions before pointing at a deployment. See
[examples/functional-regression](../../examples/functional-regression/README.md).

## How opaque plugs in (future work, other repo)

```python
def clipped_grad(loss_fn, *, clipping_norm, normalize_by, params, data, federation, batch_size):
    model = ifed.FunctionalModel(loss_fn, params=params, data=data, batch_size=batch_size)

    def aggregate(states: List[AgentState]) -> AggrState:        # pickled, runs server-side
        clipped = [clip_to_norm(s.params, clipping_norm) for s in states]   # per-CLIENT clip
        return AggrState(params=tree_sum(clipped))               # sensitivity ≤ clipping_norm

    task = federation.create_task(model, aggregate=aggregate, ...)

    def grad_fn(p, *, state):                                    # central-opaque call shape
        out = task.run_iteration(RoundInput(params=p))
        return ClippedPytree(scale(out.params, 1 / normalize_by),
                             max_norm=clipping_norm / normalize_by), state

    return grad_fn, FixedClipState()
```

The researcher's loop — `grads, clip_state = grad_fn(params, state=clip_state)` followed by
local noise/optimizer/accounting — is byte-for-byte the central one.

## Limitations / follow-ups

- One federated round = one full iteration (child workflow + artifact round-trips): seconds
  of overhead per round. Fine for model-scale rounds; a streamed-rounds mode inside a
  single iteration workflow is the known optimization if tiny-model latency ever matters.
- The client is synchronous (`IterationHandle` is the seam for a future async/awaitable
  variant; `asyncio.to_thread(task.run_iteration, s)` works today).
- `ifed task run` does not create interactive tasks (they are SDK-driven); `task status` /
  `task logs` work on them.
- `FunctionalModel` supports `Flow.Train` only (no eval flows — the forward output *is*
  the loss) and a single dataset class.
- Agent-side per-example computation beyond what TorchScript expresses (e.g. per-example
  clipping on-device) would need engine work; the current model deliberately keeps
  clipping server-side with the client as the privacy unit.

## See also

- [Workflows](workflows.md) — the base signal/query catalog this extends.
- [PyTorch engine](pytorch-engine.md) — compile pipeline, state formats, server bridge.
- [Artifact storage](artifact-storage.md) — signed upload/download the round I/O rides on.
