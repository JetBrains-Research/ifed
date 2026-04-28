# Custom aggregation

[IFED](../../README.md) / [Docs](../README.md) / [Features](README.md) / Custom aggregation

When agents have asymmetric data sizes or you need a non-mean combination (sum, weighted average, median, top-k), write `aggregate()` to do exactly that. There is no built-in default — `aggregate()` is always your code.

## How to use

Pack whatever bookkeeping you need into `AgentState`, combine it any way you like in `aggregate()`.

### Kotlin: sample-weighted average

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

### PyTorch: sample-weighted FedAvg

Include `n_samples` in `AgentState`; weight the per-key stacks by it before averaging:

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

The same pattern extends to medians, top-k, mixture-of-experts gating, or anything else: agents publish whatever sufficient statistics you need, and `aggregate()` reduces them.

## Examples

- [kotlin-weighted-average](../../examples/kotlin-weighted-average/README.md) — agents with asymmetric dataset sizes; aggregator combines per-agent means.
- [pytorch-iris-classification](../../examples/pytorch-iris-classification/README.md) — minimal `aggregate()` (mean across agents); the entry point before extending to weighted variants.

## Reference

- [Server callbacks](../tasks/pytorch/server-callbacks.md) — `aggregate` / `finalize` for PyTorch.
- [Kotlin plan](../tasks/kotlin/plan.md) — `aggregate` / `finalize` for Kotlin.

## See also

- [Federated averaging](federated-averaging.md) — the simple case.
- [Reinforcement learning](reinforcement-learning.md) — frozen-reference aggregation patterns.
