# Server callbacks

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Server callbacks

Server-side logic in `plan.py` is plain Python — it runs in embedded CPython on the executor, not TorchScript. Define four module-level functions plus a `test()` helper.

## Required functions

| Function    | Signature                                          | Description                                              |
|-------------|----------------------------------------------------|----------------------------------------------------------|
| `init`      | `() -> ServerState`                                | Initial state (skipped if `--in` or `init:` is provided).|
| `prepare`   | `(ServerState) -> tuple[AgentState, InterState]`   | Split server state for agents and server scratch.        |
| `aggregate` | `(list[AgentState]) -> AggrState`                  | Combine agent contributions (e.g., FedAvg).              |
| `finalize`  | `(AggrState, InterState) -> ServerState`           | Produce next iteration's server state.                   |

Optional:

| Function | Signature      | Description                                  |
|----------|----------------|----------------------------------------------|
| `test`   | `() -> None`   | Eager-mode smoke test for `ifed task test`.  |

## State flow

Each iteration threads four state types through the four callbacks. `ServerState` survives between iterations; the others are scoped to one iteration:

```text
                 prev iteration's
                   ServerState
                        │
                        ▼
                  ┌──────────┐
        init()──▶│ prepare()│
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
        │aggregate│               │
        └────┬─────┘              │
             ▼                    ▼
         AggrState ──▶ ┌──────────┐
                       │finalize │
                       └────┬─────┘
                            ▼
                       next ServerState
```

- **`ServerState`** carries the global model and any persistent task counters; output of `init()` (round 0) or `finalize()` (subsequent rounds).
- **`AgentState`** ships out to each agent at the start of `federate()` and ships back at the end. Crosses the privacy boundary.
- **`InterState`** stays on the server. Use it for anything `prepare()` computes that `finalize()` will need but agents must not see — LR schedules, frozen reference weights, privacy budgets.
- **`AggrState`** is the immediate output of `aggregate()`. Consumed once by `finalize()`.

## State shapes

A common pattern is to use a `@dataclass` for `ServerState`/`InterState` and `NewType` over `dict[str, Tensor]` for `AgentState`/`AggrState`:

```python
from dataclasses import dataclass, field as dc_field
from typing import NewType

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])

@dataclass
class ServerState:
  model_params: dict[str, torch.Tensor] = dc_field(default_factory=dict)
  round: int = 0

@dataclass
class InterState:
  round: int = 0
```

These are arbitrary — pick whatever fits. The platform serializes them via the artifact storage layer.

## FedAvg recipe

The standard cross-iteration averaging pattern from [`examples/pytorch-iris-classification/plan.py`](../../../examples/pytorch-iris-classification/README.md):

```python
def init() -> ServerState:
  model = IrisClassifier()
  return ServerState(model_params=model.state_dict(), round=0)

def prepare(server_state: ServerState):
  return (
    dict(server_state.model_params),               # AgentState: weights
    InterState(round=server_state.round),          # InterState: round counter
  )

def aggregate(agent_states):
  return {
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  }

def finalize(aggr_state, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=dict(aggr_state),
    round=inter_state.round + 1,
  )
```

Each iteration's `agent_states` is a `list[dict[str, Tensor]]`; the comprehension stacks each parameter tensor across agents and averages. For weighted averaging (e.g., by sample count), include the weight in `AgentState` and use it explicitly in `aggregate()`. See [`examples/kotlin-weighted-average/`](../../../examples/kotlin-weighted-average/README.md) for the pattern.

## Threading frozen weights through `InterState`

For RL plans where a frozen reference is independent of the trainable policy, stash the ref in `InterState` during `prepare()` and re-attach in `finalize()`. The agent's `exclude_param_prefixes` filter ensures `agent_states` only contain trainable params:

```python
_REF_PREFIXES = ("ref_fc1.", "ref_fc2.")

def prepare(server_state: ServerState):
  ref_params = {k: v for k, v in server_state.model_params.items()
                if any(k.startswith(p) for p in _REF_PREFIXES)}
  return AgentState(server_state.model_params), InterState(ref_params=ref_params, round=server_state.round)

def finalize(aggr_state, inter_state: InterState) -> ServerState:
  merged = {}
  merged.update(dict(aggr_state))
  merged.update(inter_state.ref_params)   # re-attach frozen refs
  return ServerState(model_params=merged, round=inter_state.round + 1)
```

See [RL recipes](rl-recipes.md) for the full pattern.

## The `test()` helper

`test()` runs the full cycle (`init` → `prepare` → `federate` → `aggregate` → `finalize`) end-to-end in eager mode against synthetic data, in a single Python process. Used by `ifed task test <task>`. The eager `federate()` from `ifed` mirrors the C++ training loop closely enough to catch logic bugs early.

```python
def test():
  from ifed import federate

  server_state = init()
  agent_state, inter_state = prepare(server_state)

  def run_agent(name):
    dataset = [Iris.Record(...) for _ in range(10)]
    return federate(IrisClassifier, agent_state, Iris=dataset)

  s1 = run_agent("agent 1")
  s2 = run_agent("agent 2")
  agg = aggregate([s1, s2])
  final = finalize(agg, inter_state)
  print(final)
```

## Tracing during simulation

Anything you `print(...)` from plan code is forwarded to your terminal during `ifed task run`:

```python
def init() -> ServerState:
  print(f"round=0, params={list(model.state_dict().keys())}")
  ...

class IrisClassifier(nn.Module):
  def forward(self, data: Iris) -> torch.Tensor:
    print(f"batch_size={data.sepal_length.shape[0]}")
    ...
```

The mechanism works in two contexts:

- **Server callbacks** (`init`, `prepare`, `aggregate`, `finalize`) run as embedded CPython and write to the worker's stdout, which the simulator captures and forwards.
- **TorchScript hot path** (`forward`, `loss`, `preprocess`, Dataset `make()`) compiles `print(...)` to `prim::Print`, which libtorch routes through `std::cout` of the agent worker subprocess. The simulator captures it the same way.

The simulation forwards any non-JSON line from a worker; structured logback output (JSON) is routed through SLF4J and does not clutter the terminal. libtorch's own C++ warnings (e.g. dataset truncation) are visible here too.

Tracing is only active in simulation mode. When the same plan runs against a real cluster (`--server …`), the workers are remote and their stdout never reaches your terminal — use [agent log streaming](../../features/error-reporting.md) instead.

## See also

- [Model](model.md) — agent-side training loop (`federate` in C++).
- [Federate config](federate-config.md) — agent-side hyperparameters.
- [task.yaml](../task-yaml.md) — `init:` to skip `init()` and load a state file instead.
- Example with custom aggregation: [`examples/kotlin-weighted-average/`](../../../examples/kotlin-weighted-average/README.md).
