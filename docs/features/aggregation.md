# Aggregation

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Aggregation

`aggregate()` reduces per-agent results into a single value the server folds into the next round. There is **no built-in default** — every plan ships its own `aggregate()`. The shape is small for plain FedAvg and only slightly larger for weighted variants, medians, top-k, etc.

## Canonical FedAvg

Each agent runs local SGD; the server averages the resulting weights:

```python
def aggregate(agent_states):
  return {
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  }
```

`agent_states` is a `list[dict[str, Tensor]]`. The comprehension stacks each parameter tensor across agents and averages along the agent dimension. `prepare()` ships the model weights as `AgentState`; `finalize()` wraps the averaged dict back into the next `ServerState`.

## Sample-weighted FedAvg (PyTorch)

When agents have asymmetric data sizes, include `n_samples` in `AgentState` and weight the per-key stacks by it:

```python
def aggregate(agent_states):
  total = sum(s["n_samples"] for s in agent_states)
  out = {}
  for key in agent_states[0]:
    if key == "n_samples":
      continue
    out[key] = sum(s[key] * s["n_samples"] for s in agent_states) / total
  return out
```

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
