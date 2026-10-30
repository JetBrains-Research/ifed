# Metrics

[PyTorch](../README.md) / [Reference](../sdk-reference.md) / Metrics

## Metrics

Agent-side accumulators, filled in `evaluate()` and serialized via `collect()`. All are TorchScript-compatible. See [metrics](../metrics.md).

### `MetricsBundle`

**`MetricsBundle(scalars: Dict[str, float], histograms: Dict[str, List[float]])`** — the structured return of `collect()` and the type your `AgentState`/`AggrState` declare for `metrics`. `scalars` holds the suffixed tracked numbers; `histograms` holds per-bin curves (one `List[float]` per key). Read them with `state.metrics.scalars[...]` / `state.metrics.histograms[...]`. `collect()` also fills two optional fields the aggregation helpers consume: `histogram_edges` (bin boundaries per histogram key) and `avg_weights` (the `track_avg` denominator per `_avg` key).

**`bundle.after_train(name)`** / **`before_train(name)`** / **`after_epoch(name, epoch)`** / **`overall(name)`** — one scalar by the name it was tracked under, without the stage prefix or the reduction suffix, so the same call reads an agent bundle and an aggregated one. A missing name raises `KeyError` listing what that stage did report. `overall(name)` reads the keys with no stage prefix: `n`, `loss`. `after_epoch` takes the epoch it reads: one key is written per epoch, so there is no epoch-less form. The general form is **`bundle.scalar(name, at="after_train", epoch=None)`**, where `at` is `"overall"`, `"before_train"`, `"after_epoch"` or `"after_train"`.

**`bundle.histogram(name, at=..., epoch=...)`** / **`bundle.edges(name, ...)`** — one bin-count vector and the bin boundaries recorded with it (`None` if none were). **`bundle.names(at=...)`** and **`bundle.histogram_names(at=...)`** list what a stage reported, prefix and suffix stripped.

**`bundle + other`** — merges `scalars`, `histograms`, `histogram_edges` and `avg_weights` into a new bundle. A `scalars` or `histograms` key present on both sides raises `ValueError` naming the clashing keys instead of overwriting, so the `metrics += classification_metrics(metrics)` idiom fails at the merge when a tracked name collides with a derived one.

### `Metrics`

Generic accumulator with four scalar reductions plus a histogram. Scalar keys in `collect().scalars` are `{stage}_{name}_{suffix}`; the suffix (`_avg`/`_sum`/`_min`/`_max`) tells the server how to aggregate.

Because the key is plain concatenation, every `track_*` raises `ValueError` for a `name` that would forge a key another call owns: one starting with `before_train_`/`after_train_`/`after_epoch_` (the `ctx` supplies the prefix), or one the accumulator's own `update()` writes — see [reserved names](../metrics.md#reserved-names). Plain `Metrics` reserves nothing, so `track_sum("n", ...)` there is the FedAvg weight base.

**`register(self, *, avg=None, sum=None, min=None, max=None, histogram=None, weighted=True) -> Metrics`** — declare every name a `build_*` plan's `evaluate` returns, under the way it reduces across agents. Returns `self`, so it chains onto the constructor. Only the builder path needs it: a hand-written plan calls `track_*` directly and registers nothing.

- `avg` / `sum` / `min` / `max` — a plain list of names.
- `histogram` — a dict of name to the `len(counts) + 1` bin boundaries, for a name whose score is a `List[float]` of bin counts: `histogram={"latency": [0.0, 0.5, 1.0]}`. A plain list of names counts the bins with no axis behind them.
- `weighted` — how this call's `avg` names pool, since only an average carries a weight: `True` (the default) weights every score by the rows behind it, so the mean is exact over the population; `False` gives every call and every agent one vote. It covers the whole call, so a plan that wants both registers twice — `register(avg=["acc"]).register(avg=["balance"], weighted=False)` — and `weighted=False` with no `avg` name to apply to raises `TypeError`.

At least one kind is required. A name registered two ways raises `ValueError`, since the agents would then disagree and aggregation would fail.

```python
metrics = ifed.Metrics().register(
  avg=["acc"], sum=["hits"], histogram={"classes": [0.0, 1.0, 2.0, 3.0]},
)
```

**`track(self, name: str, value: Union[float, int, List[float]], ctx: EvalContext, weight: float = 1.0) -> None`** — record one score under the reduction `register` gave that name: a number, or the bin counts for a histogram. `weight` is read only by a row-weighted `avg`. An unregistered name raises `ValueError` listing what is registered. The builder calls this for every name `evaluate` returned, so a plan built with `build_*` never calls it by hand.

**`registered(self) -> List[str]`** — the names `track` accepts, which is what `evaluate` is allowed to return.

**`metric_schema(self) -> Dict[str, Union[str, Tuple[float, ...], None]]`** — a build-time snapshot of unprefixed metric definitions. A scalar maps to its reduction (`"avg"`, `"sum"`, `"min"`, or `"max"`); a histogram maps to a tuple of boundaries, or `None` for an axis-free histogram. Weighted and unweighted averages both use the `"avg"` wire reduction. Built-in accumulators include their own scalar definitions; `BinaryMetrics` also includes ROC histograms when `auc_bins > 0`. Custom accumulators can override this method and extend `super().metric_schema()`. The method runs in Python, outside TorchScript.

```python
metrics = ifed.Metrics().register(avg=["accuracy"], histogram={"age": [0.0, 10.0, 20.0]})
metrics.metric_schema()  # {"accuracy": "avg", "age": (0.0, 10.0, 20.0)}
```

**`track_avg(self, name: str, value: float, ctx: EvalContext, weight: float = 1.0) -> None`** — track a mean: `sum(value * weight) / sum(weight)`.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar to record this call.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.
- `weight` — the denominator contributed by this call (default `1.0` = one call, one vote). Pass the batch's row count to make the mean exact over ragged batches; the accumulated denominator travels in `MetricsBundle.avg_weights` so `aggregate_metrics` pools across agents exactly instead of averaging per-agent means. Must be finite and non-negative — a negative, NaN or infinite weight raises `ValueError` (note that under TorchScript `1.0 / 0.0` yields `inf` instead of raising).

```python
self.metrics.track_avg("mse", F.mse_loss(out, tgt).item(), ctx)
self.metrics.track_avg("mse", F.mse_loss(out, tgt).item(), ctx, weight=float(tgt.numel()))
```

**`track_sum(self, name: str, value: float, ctx: EvalContext) -> None`** — track a sum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar to add this call.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_sum("n_outliers", 3.0, ctx)
```

**`track_min(self, name: str, value: float, ctx: EvalContext) -> None`** — track a running minimum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar compared against the current minimum.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_min("best_loss", loss.item(), ctx)
```

**`track_max(self, name: str, value: float, ctx: EvalContext) -> None`** — track a running maximum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar compared against the current maximum.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_max("peak_reward", reward.item(), ctx)
```

**`track_histogram(self, name: str, values: List[float], ctx: EvalContext) -> None`** — accumulate a per-bin list, summed element-wise across calls and (after `aggregate_metrics`) across agents.

- `name` — the histogram name (stage-prefixed in the collected key).
- `values` — the per-bin list; the same call site must always produce the same length.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_histogram("score", [3.0, 7.0, 12.0], ctx)
```

**`collect(self) -> MetricsBundle`** — bundle all tracked metrics (`scalars` + `histograms`) for `dump()`.

```python
return AgentState(params=dump_params(), metrics=self.metrics.collect())
```

### `BinaryMetrics`

**`BinaryMetrics(threshold: float = 0.0, auc_bins: int = 0)`** — binary classification confusion matrix, optionally with a score histogram for ROC-AUC and PR-AUC. Subclass of `Metrics` (so `track_*`/`collect` are available). Reserves `n`, `tp`, `fp`, `tn`, `fn`, `roc_pos`, `roc_neg` for `update()` — the last two regardless of `auc_bins`.

- `threshold` — decision boundary applied to the raw logits in `update()`: a row is predicted positive when `logit > threshold`. The default `0.0` corresponds to a sigmoid probability of 0.5 (since `sigmoid(0) = 0.5`); raise it to demand more confidence before predicting positive, lower it to predict positive more readily.
- `auc_bins` — number of equal-width buckets over `sigmoid(logit)` for the score histogram. `0` (default) tracks only the confusion matrix. When `> 0`, `update()` also accumulates one `roc_pos`/`roc_neg` `List[float]` per stage under `collect().histograms` (keys `{stage}roc_pos`/`{stage}roc_neg`), each summed element-wise across agents so [`classification_metrics`](#server-side-aggregation) adds pooled `roc_auc` and `pr_auc` (exact up to bin resolution — ≈1e-3 at 100, ≈1e-4 at 500). The histograms stay in the aggregated bundle and survive the `+=` merge, so your script can read them from `task.result()` to plot the curve.

**`update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate TP/FP/TN/FN/N, plus the score histogram when `auc_bins > 0`.

- `logits` — raw pre-sigmoid model outputs; thresholded at `threshold` for the confusion matrix, binned through `sigmoid` for the histogram.
- `targets` — ground-truth labels (`0`/`1`).
- `ctx` — the `EvalContext` (stage/epoch) for this call.

```python
self.metrics = BinaryMetrics(auc_bins=100)   # omit auc_bins for confusion matrix only
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["target"], ctx)
```

Derive `accuracy`/`precision`/`recall`/`f1`/`fpr`/`fnr`/`tnr` (and `roc_auc` + `pr_auc` when `auc_bins > 0`) on the server with [`classification_metrics`](#server-side-aggregation); pass `target_tpr=` there to also pick a deployment threshold at a target recall.

### `MulticlassMetrics`

**`MulticlassMetrics(num_classes: int)`** — per-class confusion counts. Reserves `n`, `correct` and per-class `tp_{i}`/`fp_{i}`/`fn_{i}` for `update()`.

- `num_classes` — the number of classes.

**`update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate per-class counts.

- `logits` — `[batch, num_classes]` raw scores.
- `targets` — `[batch]` class indices.
- `ctx` — the `EvalContext` (stage/epoch) for this call.

Target shape must match `logits.argmax(dim=1)` exactly; broadcasting is rejected. For spatial predictions `[batch, classes, height, width]`, use targets `[batch, height, width]`.

```python
self.metrics = MulticlassMetrics(num_classes=10)
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

Derive with [`multiclass_metrics(metrics, num_classes)`](#server-side-aggregation).

### `RegressionMetrics`

**`RegressionMetrics()`** — squared/absolute error + target stats. Reserves `n`, `se`, `ae`, `target_sum`, `target_sq_sum` for `update()`.

**`update(self, predictions: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate error sums.

- `predictions` — the model's predicted values.
- `targets` — the ground-truth values.
- `ctx` — the `EvalContext` (stage/epoch) for this call.

```python
self.metrics = RegressionMetrics()
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["target"], ctx)
```

Derive `mse`/`mae`/`r2` with [`regression_metrics`](#server-side-aggregation).

---

## Server-side aggregation

Used in your module-level `aggregate()` callback. See [metrics](../metrics.md) and [server callbacks](../server-callbacks.md).

Each `*_metrics` function derives one group per stage prefix — no prefix, `before_train_`, `after_train_`, `after_epoch_`, `after_epoch_{i}_` — so a name that merely ends in `n`, such as a tracked `train_n`, is not a group. A bare `n` carrying none of the counts a function reads (the FedAvg weight base) derives nothing.

**`aggregate_metrics(metrics_list: list[MetricsBundle]) -> tuple[MetricsBundle, list[float]]`** — merge per-agent bundles: `scalars` by suffix (`_sum`→sum, `_avg`→avg, `_min`→min, `_max`→max, suffixes stripped), `histograms` element-wise sum (mismatched lengths raise `ValueError`). Returns the pooled raw counts; turn them into metrics with a `*_metrics` function.

- Every input scalar key requires a supported reduction suffix. Use `Metrics.track_sum("n", ...)` / `track_avg("loss", ...)` followed by `collect()`, or construct `MetricsBundle({"n_sum": 10.0, "loss_avg": 0.5}, {})` manually. A scalar such as `loss` without a suffix invalidates its entire bundle: aggregation warns with the input index and key, skips the bundle, and returns a zero weight for it. If none remain valid, it raises `ValueError`. Built-in strategies also exclude the skipped agent's parameters and count the rejection toward `max_skipped_share`. Histogram names need no suffix. Aggregated and derived bundles contain result scalars with suffixes stripped; they are not unreduced agent inputs for another call to this helper.
- `metrics_list` — the per-agent bundles (`[s.metrics for s in agent_states]`). Invalid values or metadata references skip the entire bundle with a `RuntimeWarning` identifying its index. An `avg_weights` key must reference an existing `_avg` scalar; a `histogram_edges` key must reference an existing histogram. The largest group agreeing on scalar keys, weight keys, histogram keys, lengths and boundaries is pooled; smaller groups are skipped.
- When the largest schema groups tie, aggregation pools their **compatible shared metrics** and warns with bounded names of omitted keys. All surviving agents contribute to the shared results. A metric present only on some shards is omitted; an `_avg` metric is also omitted if only some survivors supply its denominator. Histograms with different lengths or boundaries are omitted. Omitting a key does not skip an agent or consume `max_skipped_share`. If no compatible metrics remain, aggregation raises `ValueError`; an empty input returns an empty bundle.
- Histogram boundaries must be finite, strictly increasing, and have one more entry than the bin counts. Malformed boundaries skip the entire bundle. Missing boundaries form their own schema group. This helper has no plan reference; built-in strategies additionally reject undeclared metric names when the plan supplies metric declarations, and validate declared reductions and boundaries. Metrics from inactive stages may be absent. The round's `n_sum` count remains permitted even when not explicitly declared.
- Returned weights keep the original input order, with `0.0` for each skipped bundle, so passing them to `weighted_fedavg` also excludes that agent's model update. Zero-weight agents do not vote on the parameter schema when positive-weight agents survive.
- `_avg` pooling is `sum(value * weight) / sum(weight)` over the bundles' `avg_weights` denominators (`collect()` fills them); bundles that all omit a weight for a key pool to an equal-weight mean. A non-finite or negative weight skips the entire bundle with a warning naming its index.
- For each `_avg` metric, a weight exceeding **1,000,000 times the lower median of positive weights** skips the agent's entire bundle with a `RuntimeWarning` identifying its index and metric. Its returned row weight is zero. Zero weights do not set the threshold; a single positive contributor is accepted. If no bundle survives, aggregation raises `ValueError`. Built-in strategies apply the same guard, exclude the agent's parameters too, and count the rejection toward `max_skipped_share`. This matches the existing parameter-weight sanity check; it does not verify agents' claimed sample counts. Pooling normalizes valid weights before averaging to avoid intermediate weight overflow.
- **Returns** — a `(bundle, weights)` tuple: the aggregated `MetricsBundle` plus the per-agent `weights`. The weights are **raw sample counts**, not normalized — each is the agent's `n`, and only an `n` tracked with `track_sum` (i.e. an `n_sum` key) qualifies. The round's own `n` — input rows for builder FedAvg, trained rows for builder FedSGD — wins; the latest evaluation stage's `n` stands in only when no agent reports a round `n`, and it tracks dataset size only while every agent evaluates the same fraction. An `n` tracked with any other reduction is ignored and the whole population falls back to uniform `1.0` weights. Pass them straight into `weighted_fedavg`, which normalizes them to sum to 1 internally.

```python
metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
metrics += multiclass_metrics(metrics, 3)
```

**`weighted_fedavg(param_dicts: list[dict[str, torch.Tensor]], weights: list[float], max_skipped_share: float = 1.0) -> dict[str, torch.Tensor]`** — weighted average of parameter dicts.

- `param_dicts` — the per-agent parameter dicts (`[s.params for s in agent_states]`).
- `weights` — the per-agent row counts, in the same order as `param_dicts` (normalized internally to sum to 1).
- **Returns** — the averaged parameter dict, ready to store on the new `ServerState`.
- **`max_skipped_share`** — how much of the round may be skipped before the round fails, as a share of `param_dicts`. `1.0` here averages whatever is left; Built-in strategies have a separate `max_skipped_share` policy, defaulting to half, and validate against the plan schema before averaging. Skipping keeps one bad agent from failing a round, and this keeps a round that is mostly bad from passing as an average of it.
- **Raises** — `ValueError` only where no single agent is to blame: an empty `param_dicts`, no result surviving the skips below, more of them skipped than `max_skipped_share` allows, surviving weights that sum to zero or overflow a float when summed, and a parameter schema split with no majority (two different nets in one round is a task bug, not one bad agent).
- **Skips an unusable agent result** rather than fail the round, warning (`RuntimeWarning`) with the index and the reason: `params=None` or an empty params dict, a nan or inf under any key (the whole result is dropped, not just that key), a weight that is negative, not finite or not a number, no weight at all (a `weights` shorter than `param_dicts`), a weight a millionfold over the round's own median (an agent that outweighs its whole round *is* the average, not a share of it), or a parameter schema — names, shapes, dtypes — that the majority of the round disagrees with. The skipped agent's weight leaves the divisor too, so the survivors keep their relative shares, and a weight with no agent behind it is dropped the same way.

```python
params = weighted_fedavg([s.params for s in agent_states], weights)
```

**`classification_metrics(bundle: MetricsBundle, target_tpr: float | None = None) -> MetricsBundle`** — add `accuracy`/`precision`/`recall`/`f1` plus the rates `fpr` (`fp/(fp+tn)`), `fnr` (`fn/(fn+tp)`) and `tnr` (`tn/(tn+fp)`) from binary confusion counts, plus `roc_auc` (trapezoidal ROC area) and `pr_auc` (average precision) when a score histogram (`BinaryMetrics(auc_bins>0)`) is present. `recall` already serves as TPR, so no `tpr` key is emitted. Returns **only** the derived scalars (empty histograms); merge it into the aggregated bundle with `+=`: `metrics += classification_metrics(metrics)`.

- `bundle` — the aggregated `MetricsBundle` from `aggregate_metrics`.
- `target_tpr` — when set (requires `auc_bins>0`), also selects an operating point from the pooled ROC histogram: the highest threshold whose pooled TPR still clears `target_tpr`. Adds `tuned_threshold` (the threshold **as a logit**, ready for `BinaryMetrics(threshold=...)`), `tuned_tpr` and `tuned_fpr` per stage — `metrics += classification_metrics(metrics, target_tpr=0.95)`.
- `roc_auc`/`pr_auc` are `0.0` if a stage saw only one class. The `roc_pos`/`roc_neg` histograms stay in the aggregated bundle and survive the `+=` merge (read them from `task.result()` to plot the curve).
- **Requires** — a non-zero `n` plus at least one of `tp`/`fp`/`tn`/`fn` under the same prefix.

**`multiclass_metrics(bundle: MetricsBundle, num_classes: int) -> MetricsBundle`** — add `accuracy`, per-class `precision_{i}`/`recall_{i}`/`f1_{i}`, and `macro_*` from per-class confusion counts.

- `bundle` — the aggregated `MetricsBundle`.
- `num_classes` — the number of classes.
- **Requires** — a non-zero `n` plus `correct` under the same prefix.

```python
metrics, weights = aggregate_metrics(ms)
metrics += multiclass_metrics(metrics, 10)
```

**`regression_metrics(bundle: MetricsBundle) -> MetricsBundle`** — add `mse`/`mae`/`r2` from error sums. Call as `metrics += regression_metrics(metrics)`.

- `bundle` — the aggregated `MetricsBundle` from `aggregate_metrics`.
- **Requires** — a non-zero `n` plus `se` or `ae` under the same prefix.

---
