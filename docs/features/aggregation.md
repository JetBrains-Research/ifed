# Aggregation

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Aggregation

`aggregate()` reduces per-agent results into a single value the server folds into the next round. There is **no built-in default** — every plan ships its own `aggregate()`. The shape is small for plain FedAvg and only slightly larger for weighted variants, medians, top-k, etc.

## Canonical FedAvg

Each agent runs local SGD; the server averages the resulting weights. The convention is an `AgentState` NamedTuple carrying a `params` dict:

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

The comprehension stacks each parameter tensor across agents and averages along the agent dimension. `prepare()` ships the model weights as `AgentState`; `finalize()` wraps the averaged dict back into the next `ServerState`.

## Sample-weighted FedAvg (PyTorch)

When agents have asymmetric data sizes, weight each agent's params by its sample count. The `weighted_fedavg` helper does this; pair it with the per-agent weights returned by `aggregate_metrics` (derived from the evaluation split's `n`):

```python
from ifed import aggregate_metrics, multiclass_metrics, weighted_fedavg

def aggregate(agent_states: list[AgentState]) -> AggrState:
  metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
  metrics += multiclass_metrics(metrics, 3)
  return AggrState(
    params=weighted_fedavg([s.params for s in agent_states], weights),
    metrics=metrics,
  )
```

See [metrics](../tasks/pytorch/metrics.md) for `aggregate_metrics` / `weighted_fedavg`.

## Sample-weighted average (Kotlin)

```kotlin
fun aggregate(agentStates: Sequence<AgentState>): AggrState {
  val states = agentStates.toList()
  val totalSamples = states.sumOf { it.localCount.toLong() }
  val weightedSum = states.sumOf { it.localAverage * it.localCount }
  return AggrState(weightedSum = weightedSum, totalSamples = totalSamples)
}

fun finalize(aggrState: AggrState, interState: InterState): ServerState =
  ServerState(average = aggrState.weightedSum / aggrState.totalSamples)
```

The same pattern extends to medians, top-k, mixture-of-experts gating, or anything else: agents publish whatever sufficient statistics you need, `aggregate()` reduces them.

## Examples

- [pytorch-iris-classification](../../examples/pytorch-iris-classification/README.md) — minimal `aggregate()` (mean across agents).
- [kotlin-weighted-average](../../examples/kotlin-weighted-average/README.md) — agents with asymmetric dataset sizes; aggregator combines per-agent means.

## Reference

- [Server callbacks](../tasks/pytorch/server-callbacks.md) — `aggregate` / `finalize` for PyTorch.
- [Kotlin plan](../tasks/kotlin/plan.md) — `aggregate` / `finalize` for Kotlin.
- [task.yaml](../tasks/task-yaml.md) — `iterations`, `cardinality`.

## See also

- [Optimizers](optimizers.md) — pick the local-step rule.
- [Multi-epoch local training](multi-epoch.md) — let agents take more steps before averaging.
- [Reinforcement learning](reinforcement-learning.md) — frozen-reference aggregation patterns.
