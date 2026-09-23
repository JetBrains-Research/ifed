# Aggregation

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Aggregation

Aggregation combines agent contributions into the next task state.

## PyTorch

Training builders use `FedAvg` by default. It averages trained weights, using each agent's input row count as its weight. `FedSgd` combines gradients; `MetricAgg` combines evaluation metrics without parameters.

See [training options](../tasks/pytorch/federate-config.md#aggregation) for weighting and skip behavior, [strategy contracts](../tasks/pytorch/reference/strategies.md) for customization, and [custom callbacks](../tasks/pytorch/server-callbacks.md) for different state layouts. Collection plans use their own reducer and must validate their contributions.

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

- [pytorch-builder](../../examples/pytorch-builder/README.md) — built-in FedAvg with declared metric reductions.
- [kotlin-weighted-average](../../examples/kotlin-weighted-average/README.md) — agents with asymmetric dataset sizes; aggregator combines per-agent means.

## Reference

- [Server callbacks](../tasks/pytorch/server-callbacks.md) — `aggregate` / `finalize` for PyTorch.
- [Kotlin plan](../tasks/kotlin/plan.md) — `aggregate` / `finalize` for Kotlin.
- [task.yaml](../tasks/task-yaml.md) — `iterations`, `cardinality`.

## See also

- [Optimizers](optimizers.md) — pick the local-step rule.
- [Multi-epoch local training](multi-epoch.md) — let agents take more steps before averaging.
- [Reinforcement learning](reinforcement-learning.md) — frozen-reference aggregation patterns.
