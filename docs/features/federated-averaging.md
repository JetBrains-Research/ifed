# Federated averaging

[IFED](../../README.md) / [Docs](../README.md) / [Features](README.md) / Federated averaging

The canonical recipe: each agent runs local SGD on its private data, the server averages the resulting weights across agents into a new global model. FedAvg is **not built in** — every plan implements `aggregate()` itself. The shape is small.

## How to use

Write a four-line `aggregate()` over the per-agent state dicts:

```python
def aggregate(agent_states):
  return {
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  }
```

`agent_states` is a `list[dict[str, Tensor]]`. The comprehension stacks each parameter tensor across agents and averages along the agent dimension. `prepare()` ships the model weights as `AgentState`; `finalize()` wraps the averaged dict back into the next `ServerState`.

## Example

[pytorch-iris-classification](../../examples/pytorch-iris-classification/README.md) — 3-class Iris classifier with the canonical 4-line aggregate.

## Reference

- [Server callbacks](../tasks/pytorch/server-callbacks.md) — full `init`/`prepare`/`aggregate`/`finalize` reference.
- [task.yaml](../tasks/task-yaml.md) — `iterations`, `cardinality`.

## See also

- [Custom aggregation](custom-aggregation.md) — when FedAvg is not enough.
- [Optimizers](optimizers.md) — pick the local-step rule.
- [Multi-epoch local training](multi-epoch.md) — let agents take more steps before averaging.
