# Server callbacks

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Server callbacks

Server-side logic in `plan.py` is plain Python — it runs in embedded CPython, not TorchScript. Define four module-level functions plus an optional `test()` helper. `prepare`, `aggregate`, and `finalize` run on the executor every iteration; `init` runs once at compile time in the tool and ships its result with the task.

## Required functions

| Function | Signature | Description |
|---|---|---|
| `init` | `(model: <YourModel>) -> ServerState` | Initial state, **computed at compile time in the tool** and shipped with the task (skipped if `--in` or `init:` is provided). `model` is the compiled `FederatedModel` with all baked-in weights. |
| `prepare` | `(ServerState) -> tuple[AgentState, InterState]` | Split server state for agents and server scratch. |
| `aggregate` | `(list[AgentState]) -> AggrState` | Combine agent contributions (e.g., FedAvg). |
| `finalize` | `(AggrState, InterState) -> ServerState` | Produce next iteration's server state. |

Optional:

| Function | Signature | Description |
|---|---|---|
| `test` | `() -> None` | Eager-mode smoke test for `ifed task test`. |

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

## State shapes

State types are user-defined. The common convention (used by the scaffold) is a `NamedTuple` per state, with `AgentState`/`AggrState` carrying a `params` dict plus a `metrics` dict:

```python
from typing import Dict, NamedTuple

class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]

class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]

class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int

class InterState(NamedTuple):
  round: int
```

The field names are arbitrary — pick whatever fits. The platform serializes these via the artifact storage layer (tensors and plain Python data round-trip automatically).

### Custom serialization for non-tensor state

If a state holds only non-tensor data (vocabularies, scaling stats, JSON-friendly dicts), you can define `save(self, file)` and a `@classmethod load(cls, file)` on the state class to control serialization explicitly (define both or neither):

```python
class ServerState(NamedTuple):
  vocabs: Dict[str, List[str]]
  scale: Dict[str, Dict[str, float]]

  def save(self, file):
    json.dump({"vocabs": dict(self.vocabs), "scale": dict(self.scale)}, file, indent=2)

  @classmethod
  def load(cls, file) -> "ServerState":
    data = json.load(file)
    return cls(vocabs=data["vocabs"], scale=data["scale"])
```

## FedAvg recipe

The standard averaging pattern, weighted by sample count via the [metrics helpers](metrics.md):

```python
from ifed import aggregate_metrics, derive_multiclass, weighted_fedavg

def init(model: IrisClassifier) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)

def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(round=server_state.round),
  )

def aggregate(agent_states: list[AgentState]) -> AggrState:
  metrics, weights = aggregate_metrics(
    [s.metrics for s in agent_states],
    derive=derive_multiclass(3),
  )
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
    metrics={},
  )
```

## Frozen reference weights — bake into the artifact

For RL plans with a frozen reference policy (DPO, DRPO, KTO, distillation), bake the reference weights into the scripted `model.pt` at compile time via plain `torch.load(...)` directly inside `__init__`. The ref never enters `ServerState`, so there is no per-iteration bandwidth cost.

```python
def init(model: DPOModel) -> ServerState:
  # Filter out frozen ref keys — only policy weights travel through ServerState.
  policy = {k: v for k, v in model.state_dict().items()
            if not k.startswith("ref_fc1.")}
  return ServerState(model_params=policy, round=0)
```

The `init(model)` callback receives the same model, so you can seed `ServerState` from the same weights without re-loading them. See [external weights](external-weights.md) and [RL recipes](rl-recipes.md).

## The `test()` helper

`test()` compiles the plan and runs the full federated pipeline (`init` → `prepare` → agent training → `aggregate` → `finalize`) end-to-end against synthetic data, in a single process. Used by `ifed task test <task>`. Drive it with `play()` from `ifed_player`:

```python
def test():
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
def init(model: DPOModel) -> ServerState:
  print(f"round=0, params={list(model.state_dict().keys())}")
  ...

class IrisClassifier(FederatedModel):
  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    print(f"batch_size={data['features'].shape[0]}")
    ...
```

The mechanism works in two contexts:

- **Server callbacks** (`prepare`, `aggregate`, `finalize` on the executor each iteration, and `init` at compile time in the tool) run as embedded CPython and write to stdout, which the tool/simulator captures and forwards.
- **TorchScript hot path** (`source`, `forward`, `loss`, `evaluate`) compiles `print(...)` to `prim::Print`, which libtorch routes through `std::cout` of the agent worker subprocess. The simulator captures it the same way.

Tracing is only active in simulation mode. When the same plan runs against a real cluster (`--server …`), the workers are remote and their stdout never reaches your terminal — use [agent log streaming](../../features/error-reporting.md) instead.

## See also

- [Model](model.md) — agent-side training loop.
- [Metrics](metrics.md) — `aggregate_metrics`, `weighted_fedavg`, derive functions.
- [Federate config](federate-config.md) — agent-side hyperparameters.
- [task.yaml](../task-yaml.md) — `init:` to skip `init()` and load a state file instead.
