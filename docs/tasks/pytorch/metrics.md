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
               ctx: EvalContext) -> None:
    self.metrics.update(output, data["label"].long(), ctx)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics=self.metrics.collect())
```

The accumulator is a submodule with no trainable parameters, so it stays out of the federated state. Because each agent round runs in a fresh process, the accumulator starts empty every round — no manual reset needed.

### Available accumulators

| Class | `update(...)` signature | Tracks |
|---|---|---|
| `BinaryMetrics(threshold=0.0, auc_bins=0)` | `update(logits, targets, ctx)` | TP/FP/TN/FN counts (+ score histogram if `auc_bins > 0`) |
| `MulticlassMetrics(num_classes)` | `update(logits, targets, ctx)` | per-class TP/FP/FN + correct count |
| `RegressionMetrics()` | `update(predictions, targets, ctx)` | squared/absolute error + target moments |
| `Metrics` | — | base class; generic tracking only |

#### Binary ROC-AUC & PR-AUC

Pass `auc_bins > 0` to `BinaryMetrics` to also accumulate a score histogram. Each agent bins `sigmoid(logit)` into `auc_bins` equal-width buckets split by label; because the buckets sum across agents, the server reconstructs the *pooled* ROC and precision–recall curves, and `derive_classification` adds `roc_auc` (trapezoidal ROC area) and `pr_auc` (average precision) — exact up to bin resolution (≈1e-3 at 100 bins, ≈1e-4 at 500), not a per-agent average.

```python
self.metrics = BinaryMetrics(auc_bins=100)   # accuracy/precision/recall/f1 + roc_auc + pr_auc
```

The histogram is a sufficient statistic, not a user-facing metric: it travels agent→server as `2 * auc_bins` `roc_pos_{j}`/`roc_neg_{j}` keys, but `derive_classification` drops those bins from the derived output, leaving just the two AUC scalars. Both are `0.0` when a stage saw only one class (AUC needs both positives and negatives). Prefer `pr_auc` over `roc_auc` on heavily imbalanced data, where ROC-AUC looks deceptively high.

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

`EvalContext(stage, epoch=-1)` namespaces metrics by phase so the same name doesn't collide between `BEFORE_TRAIN` and `AFTER_TRAIN`. `evaluate()` receives one as its `ctx` argument — pass it straight through, or build your own (e.g. `EvalContext(EvalStage.NONE)`) to track outside a stage.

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

`aggregate_metrics` only sums the raw counts across agents; a `derive` callback turns those pooled counts into the human-readable metrics. Every derived key keeps the stage prefix of the counts it came from (`before_train_`, `after_epoch_<n>_`, `after_train_`), and the raw counts stay in the dict alongside the derived values. A rate is `0.0` whenever its denominator is `0`.

#### `derive_classification(metrics, target_tpr=None)`

From the pooled binary confusion counts (`tp`/`fp`/`tn`/`fn`/`n`) it adds, per stage:

| Key | Formula | Meaning |
|---|---|---|
| `accuracy` | `(tp + tn) / n` | overall correct fraction |
| `precision` | `tp / (tp + fp)` | positive predictive value |
| `recall` | `tp / (tp + fn)` | true-positive rate (TPR / sensitivity) |
| `f1` | harmonic mean of precision & recall | balanced P/R score |
| `fpr` | `fp / (fp + tn)` | false-positive rate (fall-out) |
| `fnr` | `fn / (fn + tp)` | false-negative rate (miss rate) |
| `tnr` | `tn / (tn + fp)` | true-negative rate (specificity) |

`recall` already *is* TPR, so no separate `tpr` key is emitted. When the accumulator carried a score histogram (`BinaryMetrics(auc_bins>0)`) it also adds `roc_auc` and `pr_auc` (both `0.0` if a stage saw only one class) and drops the raw `roc_pos_{j}`/`roc_neg_{j}` bins from the output.

**Operating-point tuning.** Pass `target_tpr` (requires `auc_bins>0`) to also pick a decision threshold from the *pooled* ROC histogram — the highest threshold whose pooled TPR still clears the target. It adds three keys per stage:

| Key | Meaning |
|---|---|
| `tuned_threshold` | the chosen threshold **as a logit** — plug straight into `BinaryMetrics(threshold=...)` for the next round |
| `tuned_tpr` | pooled TPR at that threshold (`>= target_tpr`) |
| `tuned_fpr` | pooled FPR at that threshold |

```python
metrics, weights = aggregate_metrics(
  [s.metrics for s in agent_states],
  derive=lambda m: derive_classification(m, target_tpr=0.95),
)
# metrics["after_train_tuned_threshold"] → logit to deploy at ≥95% recall
```

The tuning reads the histogram before it is dropped, so it needs no agent→server traffic beyond the `auc_bins` you already pay for. `derive=` takes a single-argument callable, so bind the target with a lambda (as above).

#### `derive_multiclass(num_classes)`

A factory — `derive_multiclass(3)` returns the `derive` callable. From `n`, `correct`, and per-class `tp_{c}`/`fp_{c}`/`fn_{c}` it adds, per stage:

| Key | Formula |
|---|---|
| `accuracy` | `correct / n` |
| `precision_{c}` / `recall_{c}` / `f1_{c}` | per-class precision / recall / F1 |
| `macro_precision` / `macro_recall` / `macro_f1` | unweighted mean over the classes that appeared |

#### `derive_regression(metrics)`

From `n`, `se` (sum of squared error), `ae` (sum of absolute error) and the target moments it adds, per stage:

| Key | Formula |
|---|---|
| `mse` | `se / n` |
| `mae` | `ae / n` |
| `r2` | `1 - se / ss_tot` (`0.0` when the target is constant) |

### `weighted_fedavg(param_dicts, weights)`

Sample-weighted average of parameter dicts — standard weighted FedAvg. Pair it with the `weights` returned by `aggregate_metrics`, or pass your own per-agent counts.

## See also

- [Model — evaluation](model.md#evaluation) — the `evaluate()` method contract.
- [Evaluation feature](../../features/evaluation.md) — stages and held-out splits.
- [Federate config](federate-config.md) — `TrainEvaluate`, `EvalStage`.
- [Server callbacks](server-callbacks.md) — `aggregate` / `finalize`.
