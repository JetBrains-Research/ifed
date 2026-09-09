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
    return AgentState(params=dump_params(), metrics=self.metrics.collect())
```

`collect()` returns a `MetricsBundle(scalars, histograms)` — `scalars` is the suffixed `Dict[str, float]` of tracked numbers, `histograms` a `Dict[str, List[float]]` of per-bin curves. Your `AgentState`/`AggrState` declare the field as `metrics: MetricsBundle`. The two halves are dicts — `state.metrics.scalars[...]` and `state.metrics.histograms[...]` — keyed by the full `{stage}_{name}_{suffix}` string.

Reading a key back by hand means spelling the prefix and the suffix, and the suffix is gone once the server has aggregated. The bundle reads itself instead:

```python
state.metrics.after_train("acc")     # 'after_train_acc_avg' on an agent, 'after_train_acc' after aggregation
state.metrics.after_epoch("acc", 1)
state.metrics.overall("loss")        # the keys with no stage prefix: n, loss
state.metrics.histogram("roc_pos")   # and .edges("roc_pos")
state.metrics.names()                # what this stage reported, prefix and suffix stripped
```

A name that is not there raises `KeyError` naming the ones that are.

The accumulator is a submodule with no trainable parameters, so it stays out of the federated state. Because each agent round runs in a fresh process, the accumulator starts empty every round — no manual reset needed.

### Available accumulators

| Class | `update(...)` signature | Tracks |
|---|---|---|
| `BinaryMetrics(threshold=0.0, auc_bins=0)` | `update(logits, targets, ctx)` | TP/FP/TN/FN counts (+ pooled `roc_pos`/`roc_neg` histograms if `auc_bins > 0`) |
| `MulticlassMetrics(num_classes)` | `update(logits, targets, ctx)` | per-class TP/FP/FN + correct count |
| `RegressionMetrics()` | `update(predictions, targets, ctx)` | squared/absolute error + target moments |
| `Metrics` | — | base class; generic tracking only |

#### Binary ROC-AUC & PR-AUC

Pass `auc_bins > 0` to `BinaryMetrics` to also accumulate a score histogram. Each agent bins `sigmoid(logit)` into `auc_bins` equal-width buckets split by label; because the buckets sum across agents, the server reconstructs the *pooled* ROC and precision–recall curves, and `classification_metrics` adds `roc_auc` (trapezoidal ROC area) and `pr_auc` (average precision) — exact up to bin resolution (≈1e-3 at 100 bins, ≈1e-4 at 500), not a per-agent average.

```python
self.metrics = BinaryMetrics(auc_bins=100)   # accuracy/precision/recall/f1 + roc_auc + pr_auc
```

The histogram travels as one `List[float]` per stage under `collect().histograms` — keys `{stage}roc_pos` / `{stage}roc_neg`, each `auc_bins` long. `aggregate_metrics` sums those lists element-wise across agents, so the server reconstructs the pooled curves. `classification_metrics` reads them to add the AUC scalars; the histograms stay in the aggregated bundle and survive the `+=` merge, so you can read `state.metrics.histograms["after_train_roc_pos"]` in `export()` to plot the curve. Both AUCs are `0.0` when a stage saw only one class (AUC needs both positives and negatives). Prefer `pr_auc` over `roc_auc` on heavily imbalanced data, where ROC-AUC looks deceptively high.

### Generic tracking

All accumulators inherit five tracking methods from `Metrics` for custom data:

```python
self.metrics.track_avg("loss", loss.item(), ctx)   # averaged
self.metrics.track_sum("count", n, ctx)            # summed
self.metrics.track_min("min_logit", v, ctx)        # min
self.metrics.track_max("max_logit", v, ctx)        # max
self.metrics.track_histogram("score", bins, ctx)   # per-bin list, summed element-wise
```

`track_avg(name, value, ctx, weight=1.0)` accumulates `sum(value * weight) / sum(weight)`. The default `weight=1.0` makes every call count once, which is what you want for a per-call quantity (an AUC, a learning rate) but *not* for a per-record mean computed batch by batch: a ragged final batch then weighs as much as a full one. Pass the batch's row count and the mean becomes exact — over your own batches and across agents, since the denominator travels to the server in `MetricsBundle.avg_weights`:

```python
self.metrics.track_avg("loss", loss.item(), ctx, weight=float(data["label"].numel()))
```

`weight` must be finite and non-negative — a negative, NaN or infinite weight raises `ValueError` at the call site. Watch out for `1.0 / n` idioms: under TorchScript a division by zero yields `inf` instead of raising.

`aggregate_metrics` pools an `_avg` key as `sum(value * weight) / sum(weight)`, so a 1000-record agent outranks a 10-record one. A bundle that ships no weight for a key counts as weight `1.0` there, which makes the pooled value an equal-weight mean when no bundle carries `avg_weights` at all (hand-built bundles). `collect()` always ships `avg_weights`, so with `weight` left at its default the pooling is call-count-weighted — an agent that made two `track_avg` calls outweighs one that made a single call.

`track_histogram(name, values, ctx)` accumulates a `List[float]` (e.g. a calibration or score histogram) under `collect().histograms[{stage}name]`, summing element-wise across calls and — after `aggregate_metrics` — across agents. The same call site must always produce the same bin count.

`collect()` returns a `MetricsBundle(scalars, histograms)` plus two optional fields the server-side helpers read — `histogram_edges` (bin boundaries) and `avg_weights` (the `track_avg` denominators). Scalar keys are suffixed by reduction (`_avg`/`_sum`/`_min`/`_max`) and prefixed by stage (`before_train_`, `after_epoch_<n>_`, `after_train_`); histogram keys carry only the stage prefix. Use `EvalContext(EvalStage.NONE)` to track without a stage prefix (e.g. training loss inside `loss()`):

```python
def loss(self, output, data):
  l = torch.nn.functional.cross_entropy(output, data["label"].long())
  self.metrics.track_avg("train_loss", l.item(), EvalContext(EvalStage.NONE))
  return l
```

### Reserved names

A collected key is `{stage}{name}{suffix}`, plain concatenation — so two `track_*` calls with different `name`/`ctx` pairs can spell the same key and merge into one number. The `track_*` methods reject the two names that make that possible, with a `ValueError` at the call site:

- a `name` starting with `before_train_`, `after_train_` or `after_epoch_` — the `ctx` supplies the stage prefix, so `track_sum("after_train_loss", v, EvalContext(EvalStage.NONE))` and `track_sum("loss", v, EvalContext(EvalStage.AFTER_TRAIN))` would both land on `after_train_loss_sum`;
- a `name` the accumulator's own `update()` writes:

| Accumulator | Reserved |
|---|---|
| `BinaryMetrics` | `n`, `tp`, `fp`, `tn`, `fn`, `roc_pos`, `roc_neg` (the last two regardless of `auc_bins`) |
| `MulticlassMetrics` | `n`, `correct`, and `tp_{i}`/`fp_{i}`/`fn_{i}` per class |
| `RegressionMetrics` | `n`, `se`, `ae`, `target_sum`, `target_sq_sum` |
| `Metrics` | nothing — `track_sum("n", ...)` here is the FedAvg weight base |

The suffix needs no such rule: it is terminal, so two keys can only match when both the name *and* the reduction match, which `aggregate_metrics` already rejects.

### `EvalContext`

`EvalContext(stage, epoch=-1)` namespaces metrics by phase, so the same name tracked under `BEFORE_TRAIN` and under `AFTER_TRAIN` gives two keys — provided the name itself carries no stage prefix, which `track_*` enforces (see [Reserved names](#reserved-names)). `evaluate()` receives a context as its `ctx` argument — pass it straight through, or build your own (e.g. `EvalContext(EvalStage.NONE)`) to track outside a stage.

## Server side: aggregation helpers

In `aggregate()`, combine the per-agent metric dicts and derive higher-level numbers:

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

### `aggregate_metrics(metrics_list)`

Takes the per-agent `MetricsBundle`s. Merges `scalars` by reduction suffix (`_sum` adds, `_avg` averages with the shipped `avg_weights` denominator, `_min`/`_max` reduce) and sums `histograms` element-wise across agents (raising `ValueError` on mismatched lengths). Returns `(bundle, weights)` where `bundle` is the merged `MetricsBundle` of pooled raw counts and `weights` are per-agent row counts taken from the round's own `n_sum`, falling back to the latest evaluation stage's — pass them straight to `weighted_fedavg`. Turn the pooled counts into human-readable metrics with a `*_metrics` function (next).

Every agent must report the **same** `scalars`, `histograms` and `avg_weights` keys: a bundle whose key set differs from its peers' raises `ValueError` naming the divergent keys and which bundles hold or lack them, rather than letting the absent agent silently drop out of one metric while counting in the others. Track unconditionally — don't guard a `track_*` call with a data-dependent `if`, and don't skip `track_histogram` when a batch happens to have no matching rows.

### Metric functions

`aggregate_metrics` only reduces the raw counts across agents; a `*_metrics` function turns those pooled counts into the human-readable metrics. Each is a `MetricsBundle -> MetricsBundle` that reads `bundle.scalars` (and, for classification, `bundle.histograms`) and returns **only the derived scalars** — it does not echo back the input counts or histograms. Merge it into the aggregated bundle with `+=` — `metrics += classification_metrics(metrics)` — so the result holds the raw counts, the histograms, and the derived values together (`MetricsBundle.__add__` merges `scalars`, `histograms`, `histogram_edges` and `avg_weights`). Every derived key keeps the stage prefix of the counts it came from (`before_train_`, `after_epoch_<n>_`, `after_train_`, or no prefix for counts tracked under `EvalStage.NONE` — which is what `Flow.Evaluate` passes to `evaluate()`). A rate is `0.0` whenever its denominator is `0`.

**`+=` refuses to overwrite.** `MetricsBundle.__add__` raises `ValueError` naming the clashing keys when both sides hold the same `scalars` or `histograms` key. `aggregate_metrics` has already stripped the reduction suffix, so a tracked `accuracy` and a derived `accuracy` are one key: tracking under a derived name — `accuracy`, `precision`, `recall`, `f1`, `fpr`, `fnr`, `tnr`, `roc_auc`, `pr_auc`, `tuned_*`, `precision_{i}`, `recall_{i}`, `f1_{i}`, `macro_*`, `mse`, `mae`, `r2` — fails at the merge instead of losing one of the two values. The same check catches two accumulators on one model writing the same keys.

**Which groups derive.** A `*_metrics` function emits one group per stage prefix whose `n` is non-zero and which carries at least one of the counts that function reads: `tp`/`fp`/`tn`/`fn` for `classification_metrics`, `correct` for `multiclass_metrics`, `se`/`ae` for `regression_metrics`. Group detection accepts only the prefixes `EvalContext` can produce — none, `before_train_`, `after_train_`, `after_epoch_`, `after_epoch_{i}_` — so a count of your own like `train_n` is not a `train_` group. A bare `n` with no companion counts (`track_sum("n", ...)` on a plain `Metrics`, the FedAvg weight base) derives nothing.

#### `classification_metrics(metrics, target_tpr=None)`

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

`recall` already *is* TPR, so no separate `tpr` key is emitted. When the accumulator carried a score histogram (`BinaryMetrics(auc_bins>0)`) it reads `bundle.histograms` (`{stage}roc_pos` / `{stage}roc_neg`) to add `roc_auc` and `pr_auc` (both `0.0` if a stage saw only one class); those histograms stay in the aggregated bundle and survive the `+=` merge — read them in `export()` to plot the pooled ROC curve.

**Operating-point tuning.** Pass `target_tpr` (requires `auc_bins>0`) to also pick a decision threshold from the *pooled* ROC histogram — the highest threshold whose pooled TPR still clears the target. It adds three keys per stage:

| Key | Meaning |
|---|---|
| `tuned_threshold` | the chosen threshold **as a logit** — plug straight into `BinaryMetrics(threshold=...)` for the next round |
| `tuned_tpr` | pooled TPR at that threshold (`>= target_tpr`) |
| `tuned_fpr` | pooled FPR at that threshold |

```python
metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
metrics += classification_metrics(metrics, target_tpr=0.95)
# metrics.scalars["after_train_tuned_threshold"] → logit to deploy at ≥95% recall
```

The tuning reads the pooled histogram, so it needs no agent→server traffic beyond the `auc_bins` you already pay for.

**Plotting the pooled curve.** The summed histogram survives into the final `ServerState` (carry the bundle through `finalize`), so `export()` can sweep it into ROC points:

```python
def export(state: ServerState, dir) -> None:
  pos = state.metrics.histograms["after_train_roc_pos"]
  neg = state.metrics.histograms["after_train_roc_neg"]
  total_pos, total_neg = sum(pos) or 1.0, sum(neg) or 1.0
  tp = fp = 0.0
  points = []
  for k in range(len(pos) - 1, -1, -1):   # sweep threshold high→low
    tp += pos[k]; fp += neg[k]
    points.append({"fpr": fp / total_neg, "tpr": tp / total_pos})
  with open(os.path.join(str(dir), "roc.json"), "w") as f:
    json.dump(points, f, indent=2)
```

#### `multiclass_metrics(metrics, num_classes)`

Call it as `metrics += multiclass_metrics(metrics, 3)`. From `n`, `correct`, and per-class `tp_{c}`/`fp_{c}`/`fn_{c}` it adds, per stage:

| Key | Formula |
|---|---|
| `accuracy` | `correct / n` |
| `precision_{c}` / `recall_{c}` / `f1_{c}` | per-class precision / recall / F1 |
| `macro_precision` / `macro_recall` / `macro_f1` | unweighted mean over the classes that appeared |

#### `regression_metrics(metrics)`

From `n`, `se` (sum of squared error), `ae` (sum of absolute error) and the target moments it adds, per stage:

| Key | Formula |
|---|---|
| `mse` | `se / n` |
| `mae` | `ae / n` |
| `r2` | `1 - se / ss_tot` (`0.0` when the target is constant) |

### `weighted_fedavg(param_dicts, weights)`

Sample-weighted average of parameter dicts — standard weighted FedAvg. Pair it with the `weights` returned by `aggregate_metrics`, or pass your own per-agent counts — one per agent, in the same order. It raises `ValueError` only where no single agent is to blame: an empty `param_dicts`, no result surviving the skips below, more of the round skipped than `max_skipped` allows, surviving weights that sum to zero or overflow a float when summed, and a schema split with no majority.

An agent result it cannot use is skipped with a `RuntimeWarning` instead of failing the round — `params=None` or an empty params dict, a nan or inf anywhere in the dict, a weight that is negative, non-finite, not a number, missing entirely or a millionfold over the round's own median, or a parameter schema the majority of the round disagrees with — and its weight leaves the divisor with it. A weight with no agent behind it is dropped the same way.

`max_skipped` is how much of the round may be skipped before the round fails, as a share of `param_dicts` — `1.0` here averages whatever is left, while `FedAvg` and `FedSgd` pass their own, defaulting to half. Skipping keeps one bad agent from failing a round; `max_skipped` keeps a round that is mostly bad from passing as an average of it.

## See also

- [Model — evaluation](model.md#evaluation) — the `evaluate()` method contract.
- [Evaluation feature](../../features/evaluation.md) — stages and held-out splits.
- [Federate config](federate-config.md) — `TrainEvaluate`, `EvalStage`.
- [Server callbacks](server-callbacks.md) — `aggregate` / `finalize`.
