from typing import Dict, List, NamedTuple, Optional, Tuple, Union

import torch
import torch.nn as nn

from ifed.config import EvalContext


class MetricsBundle(NamedTuple):
  scalars: Dict[str, float]
  histograms: Dict[str, List[float]]
  histogram_edges: Optional[Dict[str, List[float]]] = ...
  avg_weights: Optional[Dict[str, float]] = ...

  def __add__(self, other: "MetricsBundle") -> "MetricsBundle":
    """Merge two bundles field by field.

    Raises ``ValueError`` naming any ``scalars`` or ``histograms`` key present in
    both, rather than letting the right-hand side overwrite it. ``histogram_edges``
    and ``avg_weights`` are not checked — on bundles from ``collect()`` their keys
    mirror ``histograms``/``scalars``, so a clash there implies one of those.
    """
    ...


class Metrics(nn.Module):
  """Generic TorchScript-compatible metrics accumulator.

  Tracks named scalars per evaluation stage with four reduction strategies:
  ``track_avg`` (mean), ``track_sum`` (sum), ``track_min`` (min), ``track_max`` (max).

  Key format in ``collect()`` output: ``{stage}_{name}_{suffix}`` where
  suffix encodes the reduction (``_avg``, ``_sum``, ``_min``, ``_max``).
  Stage prefixes: ``before_train``, ``after_epoch``, ``after_train``.
  With epoch: ``after_epoch_{i}`` for per-epoch tracking.

  Every ``track_*`` raises ``ValueError`` for a stage-prefixed ``name`` or one the
  accumulator's ``update()`` reserves; plain ``Metrics`` reserves nothing, so
  ``track_sum("n", ...)`` here is the FedAvg weight base.

  Example::

    self.metrics = Metrics()

    def evaluate(self, output, data, ctx):
      self.metrics.track_avg("mse", F.mse_loss(output, data["target"]).item(), ctx)
  """
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]
  _histograms: Dict[str, List[float]]
  _histogram_edges: Dict[str, List[float]]
  _reserved: Dict[str, bool]
  def register(
      self,
      *,
      avg: Optional[List[str]] = ...,
      sum: Optional[List[str]] = ...,
      min: Optional[List[str]] = ...,
      max: Optional[List[str]] = ...,
      histogram: Union[List[str], Dict[str, List[float]], None] = ...,
      weighted: bool = ...,
  ) -> "Metrics":
    """Register every name ``evaluate()`` returns, under the way it reduces across agents.

    ``avg``, ``sum``, ``min`` and ``max`` take a plain list of names. ``histogram`` maps a name
    to the ``len(counts) + 1`` bin boundaries its score counts into --
    ``histogram={"latency": [0.0, 0.5, 1.0]}`` -- and a plain list of names counts the bins with
    no axis behind them.

    ``weighted`` says how the call's ``avg`` names pool, since only an average carries a weight:
    ``True``, the default, weights every score by the rows behind it, so the mean is exact over
    the population; ``False`` gives every call and every agent one vote. It covers the whole
    call, so a plan wanting both registers twice, and ``weighted=False`` with no ``avg`` name
    to apply to raises ``TypeError``.

    Returns ``self``, and raises ``ValueError`` for a name already registered another way.

    Example::

      metrics = Metrics().register(avg=["acc"], sum=["hits"])
    """
    ...
  def registered(self) -> List[str]:
    """The names ``track`` accepts, which is what ``evaluate()`` is allowed to return."""
    ...
  def metric_schema(self) -> Dict[str, Union[str, Tuple[float, ...], None]]:
    """Build-time metric definitions: scalar reductions, histogram edges, or None for axis-free bins."""
    ...
  def track(
      self, name: str, value: Union[float, int, List[float]], ctx: EvalContext,
      weight: float = 1.0,
  ) -> None:
    """Record one score under the reduction ``register`` gave that name.

    ``value`` is a number, or the bin counts for a name registered as a histogram.
    ``weight`` is read only by a row-weighted ``avg``. An unregistered name raises
    ``ValueError``; the builder calls this for every name ``evaluate()`` returns.
    """
    ...
  def track_avg(self, name: str, value: float, ctx: EvalContext, weight: float = 1.0) -> None:
    """Track a scalar averaged across calls (sum of ``value * weight`` / sum of ``weight``).

    Pass ``weight`` (e.g. the batch's row count) to make the mean exact across
    ragged batches and across agents: the denominator travels in
    ``MetricsBundle.avg_weights`` and ``aggregate_metrics`` pools with it.
    ``weight`` must be finite and non-negative; anything else raises ``ValueError``.

    Raises ``ValueError`` if ``name`` is stage-prefixed or reserved by this
    accumulator's ``update()``.

    Example::

      self.metrics.track_avg("auc", 0.85, ctx)
      self.metrics.track_avg("loss", loss.item(), ctx, weight=float(target.numel()))
      # collect() -> {"after_train_auc_avg": 0.85}
    """
    ...
  def track_sum(self, name: str, value: float, ctx: EvalContext) -> None:
    """Track a scalar summed across calls.

    Raises ``ValueError`` if ``name`` is stage-prefixed or reserved by this
    accumulator's ``update()``.

    Example::

      self.metrics.track_sum("n_outliers", 3.0, ctx)
      # collect() -> {"after_train_n_outliers_sum": 12.0}
    """
    ...
  def track_min(self, name: str, value: float, ctx: EvalContext) -> None:
    """Track the minimum value across calls.

    Raises ``ValueError`` if ``name`` is stage-prefixed or reserved by this
    accumulator's ``update()``.

    Example::

      self.metrics.track_min("best_loss", loss.item(), ctx)
      # collect() -> {"after_train_best_loss_min": 0.05}
    """
    ...
  def track_max(self, name: str, value: float, ctx: EvalContext) -> None:
    """Track the maximum value across calls.

    Raises ``ValueError`` if ``name`` is stage-prefixed or reserved by this
    accumulator's ``update()``.

    Example::

      self.metrics.track_max("max_grad", grad_norm, ctx)
      # collect() -> {"after_train_max_grad_max": 12.3}
    """
    ...
  def track_histogram(self, name: str, values: List[float], ctx: EvalContext, edges: Optional[List[float]] = None) -> None:
    """Accumulate a per-bin histogram, summed element-wise across calls and agents.

    Optional ``edges`` (``len(values) + 1`` bin boundaries) are stored once per key
    and carried through aggregation, giving downstream sinks a real value axis.

    Raises ``ValueError`` if ``name`` is stage-prefixed or reserved by this
    accumulator's ``update()``.

    Example::

      self.metrics.track_histogram("score", [3.0, 7.0, 12.0], ctx)
      # collect().histograms["after_train_score"] -> [3.0, 7.0, 12.0]
    """
    ...
  def collect(self) -> MetricsBundle:
    """Return all tracked metrics as a ``MetricsBundle(scalars, histograms)``.

    Scalar keys encode their aggregation strategy via suffix
    (``_avg``/``_sum``/``_min``/``_max``); histograms are one ``List[float]`` per key.

    Example::

      def dump(self):
        return AgentState(params=dump_params(self), metrics=self.metrics.collect())
    """
    ...


class BinaryMetrics(Metrics):
  """Binary classification metrics (TorchScript-compatible).

  Tracks per-stage confusion matrix via ``update()``. With ``auc_bins > 0``,
  also tracks a score histogram for federated ROC-AUC and PR-AUC.

  Raw scalars in ``collect().scalars``:
    ``n_sum``, ``tp_sum``, ``fp_sum``, ``tn_sum``, ``fn_sum``.

  Reserved for ``update()`` — a ``track_*`` under one of these names raises
  ``ValueError``: ``n``, ``tp``, ``fp``, ``tn``, ``fn``, ``roc_pos``, ``roc_neg``
  (the last two regardless of ``auc_bins``).

  When ``auc_bins > 0``, ``collect().histograms`` carries one ``roc_pos`` and one
  ``roc_neg`` ``List[float]`` per stage (e.g. ``after_train_roc_pos``), summed
  element-wise across agents.

  Derived via ``classification_metrics``:
    ``accuracy``, ``precision``, ``recall``, ``f1``, ``fpr``, ``fnr``, ``tnr``
    and ``roc_auc`` + ``pr_auc`` when the histogram is present. The derived bundle
    holds only scalars; the histogram survives on the aggregated bundle across the
    ``+=`` merge (read it from ``task.result()`` to plot the curve).

  The histogram bins ``sigmoid(logit)`` by label; because the bins sum across
  agents, both pooled AUCs are exact up to bin resolution (≈1e-3 at 100, ≈1e-4
  at 500) — not per-agent averages.

  Example::

    self.metrics = BinaryMetrics(auc_bins=100)

    def evaluate(self, output, data, ctx):
      self.metrics.update(output, data["target"], ctx)
      loss = F.binary_cross_entropy_with_logits(output, data["target"])
      self.metrics.track_avg("loss", loss.item(), ctx)

    def dump(self):
      return AgentState(params=dump_params(self), metrics=self.metrics.collect())
  """
  auc_bins: int
  def __init__(self, threshold: float = 0.0, auc_bins: int = 0) -> None: ...
  def update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    """Accumulate confusion matrix (TP/FP/TN/FN/N), and the score histogram if ``auc_bins > 0``.

    ``logits`` are raw model outputs (before sigmoid). Predictions are
    thresholded at ``threshold`` (default 0.0 = probability 0.5); the histogram
    bins ``sigmoid(logits)`` independently of ``threshold``.

    Example::

      self.metrics.update(output, data["target"], ctx)
    """
    ...


class MulticlassMetrics(Metrics):
  """Multiclass classification metrics (TorchScript-compatible).

  Tracks per-class confusion counts via ``update()``.

  Raw metrics in ``collect()`` (per class ``i``):
    ``n_sum``, ``correct_sum``, ``tp_{i}_sum``, ``fp_{i}_sum``, ``fn_{i}_sum``

  Reserved for ``update()`` — a ``track_*`` under one of these names raises
  ``ValueError``: ``n``, ``correct``, and ``tp_{i}``/``fp_{i}``/``fn_{i}`` for
  every class ``i``.

  Derived via ``multiclass_metrics(num_classes)``:
    ``accuracy``,
    per-class ``precision_{i}``, ``recall_{i}``, ``f1_{i}``,
    ``macro_precision``, ``macro_recall``, ``macro_f1``

  Example::

    self.metrics = MulticlassMetrics(num_classes=10)

    def evaluate(self, output, data, ctx):
      self.metrics.update(output, data["target"], ctx)

    # Server:
    metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
    metrics = multiclass_metrics(metrics, 10)
  """
  num_classes: int
  def __init__(self, num_classes: int) -> None: ...
  def update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    """Accumulate per-class TP/FP/FN counts.

    ``logits`` shape ``[batch, num_classes]``, ``targets`` shape ``[batch]``
    with class indices.

    Example::

      self.metrics.update(output, data["target"], ctx)
    """
    ...


class RegressionMetrics(Metrics):
  """Regression metrics (TorchScript-compatible).

  Tracks squared/absolute error via ``update()``.

  Raw metrics in ``collect()``:
    ``n_sum``, ``se_sum``, ``ae_sum``, ``target_sum_sum``, ``target_sq_sum_sum``

  Reserved for ``update()`` — a ``track_*`` under one of these names raises
  ``ValueError``: ``n``, ``se``, ``ae``, ``target_sum``, ``target_sq_sum``.

  Derived via ``regression_metrics``:
    ``mse``, ``mae``, ``r2``

  Example::

    self.metrics = RegressionMetrics()

    def evaluate(self, output, data, ctx):
      self.metrics.update(output, data["target"], ctx)

    # Server:
    metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
    metrics = regression_metrics(metrics)
  """
  def update(self, predictions: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    """Accumulate squared error, absolute error, and target statistics.

    Example::

      self.metrics.update(output, data["target"], ctx)
    """
    ...


def classification_metrics(
    bundle: MetricsBundle, target_tpr: float | None = None,
) -> MetricsBundle:
  """Derive binary classification metrics from raw confusion counts.

  For each prefix with a non-zero ``n`` and at least one of ``tp``, ``fp``,
  ``tn``, ``fn``, adds:
    ``accuracy``, ``precision``, ``recall``, ``f1``, ``fpr``, ``fnr``, ``tnr``.

  When a score histogram is present (``BinaryMetrics(auc_bins>0)``:
  ``roc_pos`` / ``roc_neg`` histogram keys), also adds ``roc_auc`` (trapezoidal ROC)
  and ``pr_auc`` (average precision) from the pooled curves. Both are ``0.0`` if a
  stage saw only one class. The returned bundle holds only scalars; the histograms
  stay on the aggregated bundle across the ``+=`` merge.

  Pass ``target_tpr`` to also add ``tuned_threshold``/``tuned_tpr``/``tuned_fpr``.

  Merge into the aggregated bundle: ``metrics += classification_metrics(metrics)``.
  """
  ...


def multiclass_metrics(bundle: MetricsBundle, num_classes: int) -> MetricsBundle:
  """Derive multiclass classification metrics from raw per-class counts.

  For each prefix with a non-zero ``n`` and ``correct`` (per-class counts default
  to ``0.0``), from per-class ``tp_{i}``, ``fp_{i}``, ``fn_{i}`` and
  ``n``, ``correct`` keys, adds:
    ``accuracy``,
    per-class ``precision_{i}``, ``recall_{i}``, ``f1_{i}``,
    ``macro_precision``, ``macro_recall``, ``macro_f1``

  Macro averages exclude classes with zero support (no TP, FP, or FN).

  Merge into the aggregated bundle: ``metrics += multiclass_metrics(metrics, num_classes)``.
  """
  ...


def regression_metrics(bundle: MetricsBundle) -> MetricsBundle:
  """Derive regression metrics from raw error sums.

  For each prefix with a non-zero ``n`` and ``se`` or ``ae``
  (``target_sum``/``target_sq_sum`` default to ``0.0``), adds:
    ``mse`` (mean squared error),
    ``mae`` (mean absolute error),
    ``r2`` (coefficient of determination, 0.0 if target variance is zero)

  Merge into the aggregated bundle: ``metrics += regression_metrics(metrics)``.
  """
  ...


def aggregate_metrics(
    metrics_list: list[MetricsBundle],
) -> tuple[MetricsBundle, list[float]]:
  """Aggregate per-agent metric bundles.

  Scalars merge by suffix:
  ``_sum`` -> sum, ``_avg`` -> average, ``_min`` -> min, ``_max`` -> max.
  Every input scalar key must have one of these suffixes. A missing suffix
  skips the entire bundle with a ``RuntimeWarning`` identifying its index and
  key, and a zero returned weight; no valid bundles raises ``ValueError``.
  Use ``Metrics.track_sum`` / ``track_avg`` and ``collect()``, or supply keys
  such as ``n_sum`` and ``loss_avg`` manually. Built-in strategies apply the
  same validation, exclude skipped parameters, and enforce ``max_skipped_share``.
  Histogram names need no reduction suffix. Aggregated and derived bundles
  contain output scalars with suffixes stripped; they are not unreduced agent
  inputs for another call to this helper.
  ``_avg`` pools as ``sum(value * weight) / sum(weight)`` over the bundles'
  ``avg_weights``; a bundle with no weight for a key counts as weight ``1.0``.
  A non-finite or negative weight skips its entire bundle with a ``RuntimeWarning``.
  For each averaged metric, weights above a million times the lower median of
  positive weights skip the entire bundle with a ``RuntimeWarning``; its returned
  row weight is zero. Zero weights do not set the threshold. No survivors raises
  ``ValueError``. Large valid weights are normalized before pooling.
  Strips suffixes from result keys. Histograms sum element-wise across agents
  (raising ``ValueError`` on mismatched lengths).

  Invalid values or metadata references skip the entire bundle. A weight must
  refer to an existing ``_avg`` scalar and boundaries to an existing histogram.
  The largest group agreeing on metric keys, histogram lengths and boundaries
  is pooled. Smaller groups are skipped; equally large groups pool their shared,
  compatible metrics with a warning naming omitted keys. All surviving agents
  contribute to shared metrics. Omitted keys do not count as skipped agents.
  An averaged metric is omitted if some survivors supply its weight and others
  do not. Histograms require matching lengths and boundaries. No compatible
  shared metrics raises ``ValueError``; an empty input returns an empty bundle.

  Malformed histogram boundaries skip the entire bundle with a ``RuntimeWarning``.
  Boundaries must be finite, strictly increasing, and have ``len(counts) + 1`` entries.
  No survivors raises ``ValueError``. Missing boundaries form their own group.

  Raises ``ValueError`` if the same base name has different suffixes
  (e.g., both ``x_sum`` and ``x_avg``).

  Returns ``(bundle, weights)`` where weights are the per-agent row counts
  reported as ``n`` with ``track_sum`` (``n_sum``): the round's own ``n`` --
  every row the agent holds -- and only if no agent reports one,
  the latest evaluation stage's ``n`` as a proxy, which tracks dataset size
  only while every agent evaluates the same fraction. An ``n`` tracked with
  any other reduction does not qualify, and the whole population falls back
  to uniform ``1.0`` weights. Weights retain input order, with ``0.0`` for skipped
  bundles, so ``weighted_fedavg`` excludes their model updates too.

  Example::

    from ifed import aggregate_metrics, classification_metrics, weighted_fedavg

    def aggregate(agent_states):
      metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
      metrics = classification_metrics(metrics)
      return AgentState(
        params=weighted_fedavg([s.params for s in agent_states], weights),
        metrics=metrics,
      )
  """
  ...


def weighted_fedavg(
    param_dicts: list[dict[str, torch.Tensor]],
    weights: list[float],
    max_skipped_share: float = 1.0,
) -> dict[str, torch.Tensor]:
  """Weighted federated averaging of model parameters.

  Normalizes ``weights`` to sum to 1, then returns a weighted sum of
  the parameter dicts.

  Weights are row counts, one per agent in the same order. Zero-weight agents
  are skipped before selecting a parameter schema if positive-weight agents survive.

  An agent result the average cannot use is skipped, with a
  ``RuntimeWarning`` naming which and why, so one broken agent cannot fail
  the round: ``params=None`` or an empty params dict, a nan or inf under
  any key (the whole result goes, not that key), a weight that is negative,
  not finite or not a number, no weight at all (a ``weights`` shorter than
  ``param_dicts``), a weight a millionfold over the round's own median, or
  a parameter schema -- names, shapes, dtypes -- that the majority of the
  round disagrees with. A skipped weight leaves the divisor, so the agents
  that remain keep their shares of each other, and a weight with no agent
  behind it is dropped with the same warning.

  ``max_skipped_share`` is the maximum fraction of agent results that may be skipped.
  ``1.0`` (the default here)
  averages whatever is left, ``0.0`` fails on the first unusable result.
  ``FedAvg`` and ``FedSgd`` enforce their own limit, which defaults to half.

  Raises ``ValueError`` only where no single agent is to blame: an empty
  ``param_dicts``, no result surviving the skips, more of them skipped than
  ``max_skipped_share`` allows, surviving weights that sum to zero or overflow a
  float when summed, and a parameter schema split with no majority to
  believe over the rest.

  Example::

    metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
    params = weighted_fedavg([s.params for s in agent_states], weights)
  """
  ...
