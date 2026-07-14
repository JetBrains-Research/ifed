# Server callbacks

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Server callbacks

Server-side logic in `plan.py` is plain Python — it runs in embedded CPython, not TorchScript. Define three module-level functions plus optional `init` and `export` helpers, and a `__main__` block for [play mode](#play-mode). `prepare`, `aggregate`, and `finalize` run on the executor every iteration; `init` produces the first server state at task runtime when the task selects the plan initializer; `export` runs in the tool after the task completes.

## Required functions

| Function | Signature | Description |
|---|---|---|
| `prepare` | `(ServerState) -> tuple[AgentState, InterState]` | Split server state for agents and server scratch. |
| `aggregate` | `(list[AgentState]) -> AggrState` | Combine agent contributions (e.g., FedAvg). |
| `finalize` | `(AggrState, InterState) -> ServerState` | Produce next iteration's server state. |

Optional:

| Function | Signature | Description |
|---|---|---|
| `init` | `(dir: Optional[Path]) -> ServerState` | Produces the plan-owned first `ServerState` at task runtime. An interactive client chooses it with its first `iterate()` call without a state; a non-interactive task chooses it by omitting `initial_state`. `dir` is the `--input` seed directory, or `None` when unseeded. Omit it to default-seed (see below). |
| `export` | `(state, dir) -> None` | Runs in the tool after the task completes. Receives the final `ServerState`; writes result files into the `--output` directory. |
| `test` | `() -> None` | Eager-mode smoke test for `ifed task play`. |

There is no required combination — a plan may define any, all, or none of `init`/`export`.

## State flow

Each iteration threads four state types through the four callbacks. `ServerState` survives between iterations; the others are scoped to one iteration:

```text
                 prev iteration's
                   ServerState
                        │
                        ▼
                  ┌──────────┐
        init()──▶│ prepare() │
                  └────┬─────┘
                       │
              ┌────────┴───────────┐
              ▼                    ▼
         AgentState           InterState
              │              (server-only)
        ┌─────┼──────┐            │
        ▼     ▼      ▼            │
       agent1 …    agentN         │
        │     │      │            │
        ▼     ▼      ▼            │
        AgentState (returned)     │
              │                   │
              ▼                   │
        ┌──────────┐              │
        │ aggregate│              │
        └────┬─────┘              │
             ▼                    ▼
         AggrState ──▶ ┌──────────┐
                       │ finalize │
                       └────┬─────┘
                            ▼
                       next ServerState
```

- **`ServerState`** carries the global model and any persistent task counters; output of `init()` (round 0) or `finalize()` (subsequent rounds).
- **`AgentState`** ships out to each agent at the start of the round and ships back at the end. Crosses the privacy boundary. It is what `load()` consumes and `dump()` returns.
- **`InterState`** stays on the server. Use it for anything `prepare()` computes that `finalize()` will need but agents must not see — LR schedules, privacy budgets, per-iteration scratch.
- **`AggrState`** is the immediate output of `aggregate()`. Consumed once by `finalize()`.

## Tasks and server-state ownership

A compiled PyTorch plan is separate from a task. The task declares a native IFED
population, computation policy, iteration limit, and mode; task creation uploads
the plan and registers it with the driver.

- An **interactive** task is waiting after `Client.create_task(task)`: no
  callback has run. `run.iterate()` starts only iteration 1 using the plan's
  `init` state. `run.iterate(server_state)` starts one iteration with the
  caller-owned state as its `sourceState`; after iteration 1, a state is
  required. `RoundHandle.result()` waits for and decodes that one iteration.
- A **non-interactive** task runs its configured number of iterations after
  registration. Omitting `Task.initial_state` selects the plan's `init` state;
  supplying `initial_state` uploads that explicit state instead. Each finalized
  state becomes the following iteration's source state inside the task.

`ModelState(params=...)` is the default `FunctionalModel` server state. It is
only a convenient shape for the default callbacks: custom plans may use any
documented serializable `ServerState` accepted by their `prepare` function.

An external privacy or sampling library belongs outside this API boundary. If it
owns current model weights, its adapter creates one native interactive task and
passes those weights as `run.iterate(ModelState(params=...))` for every request,
including the first. It does not call the plan initializer or add sampler,
loader, or privacy vocabulary to IFED.

## State shapes

State types are user-defined. The common convention (used by the scaffold) is a `NamedTuple` per state, with `AgentState`/`AggrState` carrying a `params` dict plus a `metrics` bundle (`MetricsBundle`, the return of `collect()`):

```python
from typing import Dict, NamedTuple
from ifed import MetricsBundle

class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle

class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle

class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int

class InterState(NamedTuple):
  round: int
```

The field names are arbitrary — pick whatever fits. The platform serializes these via the artifact storage layer (tensors and plain Python data round-trip automatically).

### Default seeding without `init`

Omit `init` and the plan default-seeds: `model_params` starts as `None`. The compiled `load_params` macro skips a `None` param dict, so iteration-1 agents keep the weights baked into `model.pt`. From iteration 2 on, `finalize` writes the aggregated params into `ServerState` and they flow normally. Type the seeded field accordingly:

```python
class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int
```

The agent-input `params` field is `Optional[Dict[str, torch.Tensor]]` for the same reason.

### Writing results with `export`

A task's result is the final `ServerState`. Define `export(state, dir)` to turn it into files — it runs in the tool after the task completes and writes into the `--output` directory:

```python
import json, os

def export(state: ServerState, dir) -> None:
  with open(os.path.join(str(dir), "stats.json"), "w") as f:
    json.dump({"vocabs": dict(state.vocabs), "scale": dict(state.scale)}, f, indent=2)
```

Without `export`, the raw `result.state` blob lands in `--output`. See [viewing results](../viewing-results.md) and the [trigger example](../../../examples/trigger/prepare/server.py).

## FedAvg recipe

The standard averaging pattern, weighted by sample count via the [metrics helpers](metrics.md):

```python
from ifed import MetricsBundle, aggregate_metrics, multiclass_metrics, weighted_fedavg

def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)

def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=server_state.round),
  )

def aggregate(agent_states: list[AgentState]) -> AggrState:
  metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
  metrics += multiclass_metrics(metrics, 3)
  return AggrState(
    params=weighted_fedavg([s.params for s in agent_states], weights),
    metrics=metrics,
  )

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=aggr_state.params, round=inter_state.round + 1)
```

For plain unweighted FedAvg, average the param tensors directly:

```python
def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics=MetricsBundle(scalars={}, histograms={}),
  )
```

## Frozen reference weights — bake into the artifact

For RL plans with a frozen reference policy (DPO, DRPO, KTO, distillation), bake the reference weights into the scripted `model.pt` at compile time via plain `torch.load(...)` directly inside `__init__`. The ref never enters `ServerState`, so there is no per-iteration bandwidth cost.

```python
def init(dir: Optional[Path]) -> ServerState:
  # Instantiate the model to read its initial weights; keep only policy keys.
  model = DPOModel()
  policy = {k: v for k, v in model.state_dict().items()
            if not k.startswith("ref_fc1.")}
  return ServerState(model_params=policy, round=0)
```

`init` no longer receives the model, so instantiate the model class directly to read its initial weights. The frozen ref still bakes into `model.pt` exactly as before. See [external weights](external-weights.md) and [RL recipes](rl-recipes.md).

## Play mode

`play()` compiles the plan and runs the full federated pipeline (`init` → `prepare` → agent training → `aggregate` → `finalize`) end-to-end against synthetic data, in a single process. Used by `ifed task play <task>`. Drive it from `__main__` with `play()` from `ifed_player`:

```python
if __name__ == "__main__":
  from ifed_player import play

  def random_iris(n: int) -> list[dict]:
    return [
      {
        "sepal_length": torch.randn(1).squeeze(),
        "sepal_width": torch.randn(1).squeeze(),
        "petal_length": torch.randn(1).squeeze(),
        "petal_width": torch.randn(1).squeeze(),
        "species": torch.randint(0, 3, (1,)).squeeze(),
      }
      for _ in range(n)
    ]

  play(__file__, datasets=[{"Iris": random_iris(30)}, {"Iris": random_iris(20)}])
```

`play()` arguments:

- `datasets` — a list with one entry per simulated agent; each entry maps `"DatasetName"` to a list of record dicts (field name → scalar/tensor).
- `parquets` — alternatively, a list mapping `"DatasetName"` to a parquet file path per agent.
- `agents`, `iterations` — counts (default 1 each); `agents` is implied by the length of `datasets`/`parquets`.

For a single-agent, single-phase check, `play_agent(__file__, agent_state, ("Iris", records))` runs just the agent training loop and returns the resulting `AgentState`.

## Tracing during simulation

Anything you `print(...)` from plan code is forwarded to your terminal during `ifed task run`:

```python
def init(dir: Optional[Path]) -> ServerState:
  print(f"round=0, seed_dir={dir}")
  ...

class IrisClassifier(FederatedModel):
  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    print(f"batch_size={data['features'].shape[0]}")
    ...
```

The mechanism works in two contexts:

- **Server callbacks** (`prepare`, `aggregate`, `finalize` on the executor each iteration, and `init`/`export` in the tool) run as embedded CPython and write to stdout, which the tool/simulator captures and forwards.
- **TorchScript hot path** (`source`, `forward`, `loss`, `evaluate`) compiles `print(...)` to `prim::Print`, which libtorch routes through `std::cout` of the agent worker subprocess. The simulator captures it the same way.

Tracing is only active in simulation mode. When the same plan runs against a real cluster (`--server …`), the workers are remote and their stdout never reaches your terminal — use [agent log streaming](../../features/error-reporting.md) instead.

## See also

- [Model](model.md) — agent-side training loop.
- [Metrics](metrics.md) — `aggregate_metrics`, `weighted_fedavg`, metric functions.
- [Federate config](federate-config.md) — agent-side hyperparameters.
- [task.yaml](../task-yaml.md) — `init:` sets the seed directory passed to `init(dir)`.
