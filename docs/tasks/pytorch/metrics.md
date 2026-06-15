# Metrics

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / Metrics

The `ifed` SDK ships TorchScript-compatible **metric accumulators** for the agent side and **aggregation helpers** for the server side. Together they let you compute classification/regression metrics on each agent's held-out split and combine them into task-level numbers.

## Agent side: accumulators

Create an accumulator in `__init__`, feed it in `evaluate()`, and pack the result in `dump()`:

```python
from ifed import EvalStage, EvalContext, MulticlassMetrics

class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(...)
    self.metrics = MulticlassMetrics(num_classes=3)

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor],
               stage: EvalStage, epoch: int = -1) -> None:
    self.metrics.update(output, data["label"].long(), EvalContext(stage, epoch))

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics=self.metrics.collect())
```

The accumulator is a submodule with no trainable parameters, so it stays out of the federated state. Because each agent round runs in a fresh process, the accumulator starts empty every round — no manual reset needed.

### Available accumulators

| Class | `update(...)` signature | Tracks |
|---|---|---|
| `BinaryMetrics(threshold=0.0)` | `update(logits, targets, ctx)` | TP/FP/TN/FN counts |
| `MulticlassMetrics(num_classes)` | `update(logits, targets, ctx)` | per-class TP/FP/FN + correct count |
| `RegressionMetrics()` | `update(predictions, targets, ctx)` | squared/absolute error + target moments |
| `Metrics` | — | base class; generic tracking only |

### Generic tracking

All accumulators inherit four tracking methods from `Metrics` for custom scalars:

```python
self.metrics.track_avg("loss", loss.item(), ctx)   # averaged
self.metrics.track_sum("count", n, ctx)            # summed
self.metrics.track_min("min_logit", v, ctx)        # min
self.metrics.track_max("max_logit", v, ctx)        # max
```

`collect()` returns a `Dict[str, float]`. Keys are suffixed by reduction (`_avg`/`_sum`/`_min`/`_max`) and prefixed by stage (`before_train_`, `after_epoch_<n>_`, `after_train_`). Use `EvalContext(EvalStage.NONE)` to track without a stage prefix (e.g. training loss inside `loss()`):

```python
def loss(self, output, data):
  l = torch.nn.functional.cross_entropy(output, data["label"].long())
  self.metrics.track_avg("train_loss", l.item(), EvalContext(EvalStage.NONE))
  return l
```

### `EvalContext`

`EvalContext(stage, epoch=-1)` namespaces metrics by phase so the same name doesn't collide between `BEFORE_TRAIN` and `AFTER_TRAIN`. Pass through the `stage`/`epoch` arguments your `evaluate()` receives.

## Server side: aggregation helpers

In `aggregate()`, combine the per-agent metric dicts and derive higher-level numbers:

```python
from ifed import aggregate_metrics, derive_multiclass, weighted_fedavg

def aggregate(agent_states: list[AgentState]) -> AggrState:
  metrics, weights = aggregate_metrics(
    [s.metrics for s in agent_states],
    derive=derive_multiclass(3),
  )
  return AggrState(
    params=weighted_fedavg([s.params for s in agent_states], weights),
    metrics=metrics,
  )
```

### `aggregate_metrics(metrics_list, derive=None)`

Merges the per-agent dicts by reduction suffix (`_sum` adds, `_avg` averages, `_min`/`_max` reduce). Returns `(merged_metrics, weights)` where `weights` are per-agent sample counts derived from the latest stage's `n` — pass them straight to `weighted_fedavg`. The optional `derive` callback computes derived metrics from the raw counts.

### Derive functions

| Function | Computes from counts |
|---|---|
| `derive_classification` | accuracy, precision, recall, f1 (binary) |
| `derive_multiclass(num_classes)` | accuracy + per-class & macro precision/recall/f1 |
| `derive_regression` | MSE, MAE, R² |

### `weighted_fedavg(param_dicts, weights)`

Sample-weighted average of parameter dicts — standard weighted FedAvg. Pair it with the `weights` returned by `aggregate_metrics`, or pass your own per-agent counts.

## See also

- [Model — evaluation](model.md#evaluation) — the `evaluate()` method contract.
- [Evaluation feature](../../features/evaluation.md) — stages and held-out splits.
- [Federate config](federate-config.md) — `TrainEvaluate`, `EvalStage`.
- [Server callbacks](server-callbacks.md) — `aggregate` / `finalize`.
