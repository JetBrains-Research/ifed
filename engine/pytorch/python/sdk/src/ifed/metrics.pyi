from typing import Callable, Dict, Optional

import torch
import torch.nn as nn

from ifed.config import EvalContext


class Metrics(nn.Module):
  """Generic TorchScript-compatible metrics accumulator.

  Tracks named scalars per evaluation stage with four reduction strategies:
  ``track_avg`` (mean), ``track_sum`` (sum), ``track_min`` (min), ``track_max`` (max).

  Key format in ``collect()`` output: ``{stage}_{name}_{suffix}`` where
  suffix encodes the reduction (``_avg``, ``_sum``, ``_min``, ``_max``).
  Stage prefixes: ``before_train``, ``after_epoch``, ``after_train``.
  With epoch: ``after_epoch_{i}`` for per-epoch tracking.

  Example::

    self.metrics = Metrics()

    def evaluate(self, output, data, stage, epoch=-1):
      ctx = EvalContext(stage, epoch)
      self.metrics.track_avg("mse", F.mse_loss(output, data["target"]).item(), ctx)
  """
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]
  def track_avg(self, name: str, value: float, ctx: EvalContext) -> None:
    """Track a scalar averaged across calls (sum / count).

    Example::

      self.metrics.track_avg("auc", 0.85, ctx)
      # collect() -> {"after_train_auc_avg": 0.85}
    """
    ...
  def track_sum(self, name: str, value: float, ctx: EvalContext) -> None:
    """Track a scalar summed across calls.

    Example::

      self.metrics.track_sum("n_outliers", 3.0, ctx)
      # collect() -> {"after_train_n_outliers_sum": 12.0}
    """
    ...
  def track_min(self, name: str, value: float, ctx: EvalContext) -> None:
    """Track the minimum value across calls.

    Example::

      self.metrics.track_min("best_loss", loss.item(), ctx)
      # collect() -> {"after_train_best_loss_min": 0.05}
    """
    ...
  def track_max(self, name: str, value: float, ctx: EvalContext) -> None:
    """Track the maximum value across calls.

    Example::

      self.metrics.track_max("max_grad", grad_norm, ctx)
      # collect() -> {"after_train_max_grad_max": 12.3}
    """
    ...
  def collect(self) -> Dict[str, float]:
    """Return all tracked metrics as a flat dict with suffixed keys.

    Keys encode their aggregation strategy via suffix:
    ``_avg``, ``_sum``, ``_min``, ``_max``.

    Example::

      def dump(self):
        return AgentState(params=dump_params(self), metrics=self.metrics.collect())
    """
    ...


class BinaryMetrics(Metrics):
  """Binary classification metrics (TorchScript-compatible).

  Tracks per-stage confusion matrix via ``update()``. With ``auc_bins > 0``,
  also tracks a score histogram for federated ROC-AUC and PR-AUC.

  Raw metrics in ``collect()``:
    ``n_sum``, ``tp_sum``, ``fp_sum``, ``tn_sum``, ``fn_sum``
    and, when ``auc_bins > 0``, ``roc_pos_{j}_sum`` / ``roc_neg_{j}_sum`` per bin.

  Derived via ``derive_classification``:
    ``accuracy``, ``precision``, ``recall``, ``f1``
    and ``roc_auc`` + ``pr_auc`` when the histogram is present (the raw bins are
    dropped from the derived output).

  The histogram bins ``sigmoid(logit)`` by label; because the bins sum across
  agents, both pooled AUCs are exact up to bin resolution (≈1e-3 at 100, ≈1e-4
  at 500) — not per-agent averages. It adds ``2 * auc_bins`` transfer keys per
  evaluation stage, so leave ``auc_bins=0`` unless you want AUC.

  Example::

    self.metrics = BinaryMetrics(auc_bins=100)

    def evaluate(self, output, data, stage, epoch=-1):
      ctx = EvalContext(stage, epoch)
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
  num_classes: int
  """Multiclass classification metrics (TorchScript-compatible).

  Tracks per-class confusion counts via ``update()``.

  Raw metrics in ``collect()`` (per class ``i``):
    ``n_sum``, ``correct_sum``, ``tp_{i}_sum``, ``fp_{i}_sum``, ``fn_{i}_sum``

  Derived via ``derive_multiclass(num_classes)``:
    ``accuracy``,
    per-class ``precision_{i}``, ``recall_{i}``, ``f1_{i}``,
    ``macro_precision``, ``macro_recall``, ``macro_f1``

  Example::

    self.metrics = MulticlassMetrics(num_classes=10)

    def evaluate(self, output, data, stage, epoch=-1):
      ctx = EvalContext(stage, epoch)
      self.metrics.update(output, data["target"], ctx)

    # Server:
    metrics, weights = aggregate_metrics(
      [s.metrics for s in agent_states],
      derive=derive_multiclass(10),
    )
  """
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

  Derived via ``derive_regression``:
    ``mse``, ``mae``, ``r2``

  Example::

    self.metrics = RegressionMetrics()

    def evaluate(self, output, data, stage, epoch=-1):
      ctx = EvalContext(stage, epoch)
      self.metrics.update(output, data["target"], ctx)

    # Server:
    metrics, weights = aggregate_metrics(
      [s.metrics for s in agent_states],
      derive=derive_regression,
    )
  """
  def update(self, predictions: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    """Accumulate squared error, absolute error, and target statistics.

    Example::

      self.metrics.update(output, data["target"], ctx)
    """
    ...


def derive_classification(metrics: dict[str, float]) -> dict[str, float]:
  """Derive binary classification metrics from raw confusion counts.

  For each prefix with ``tp``, ``fp``, ``tn``, ``fn``, ``n`` keys, adds:
    ``accuracy``, ``precision``, ``recall``, ``f1``

  When a score histogram is present (``BinaryMetrics(auc_bins>0)``:
  ``roc_pos_{j}`` / ``roc_neg_{j}`` keys), also adds ``roc_auc`` (trapezoidal ROC)
  and ``pr_auc`` (average precision) from the pooled curves, then drops the raw
  bins from the output. Both are ``0.0`` if a stage saw only one class.

  Use with ``BinaryMetrics`` and ``aggregate_metrics(derive=derive_classification)``.
  """
  ...


def derive_multiclass(num_classes: int) -> Callable[[dict[str, float]], dict[str, float]]:
  """Return a derive function for multiclass classification metrics.

  For each prefix with per-class ``tp_{i}``, ``fp_{i}``, ``fn_{i}`` and
  ``n``, ``correct`` keys, adds:
    ``accuracy``,
    per-class ``precision_{i}``, ``recall_{i}``, ``f1_{i}``,
    ``macro_precision``, ``macro_recall``, ``macro_f1``

  Macro averages exclude classes with zero support (no TP, FP, or FN).

  Use with ``MulticlassMetrics`` and ``aggregate_metrics(derive=derive_multiclass(num_classes))``.
  """
  ...


def derive_regression(metrics: dict[str, float]) -> dict[str, float]:
  """Derive regression metrics from raw error sums.

  For each prefix with ``n``, ``se``, ``ae``, ``target_sum``,
  ``target_sq_sum`` keys, adds:
    ``mse`` (mean squared error),
    ``mae`` (mean absolute error),
    ``r2`` (coefficient of determination, 0.0 if target variance is zero)

  Use with ``RegressionMetrics`` and ``aggregate_metrics(derive=derive_regression)``.
  """
  ...


def aggregate_metrics(
    metrics_list: list[dict[str, float]],
    derive: Callable[[dict[str, float]], dict[str, float]] | None = None,
) -> tuple[dict[str, float], list[float]]:
  """Aggregate per-agent metrics using suffix-encoded reduction strategies.

  Processes keys by suffix:
  ``_sum`` -> sum, ``_avg`` -> average, ``_min`` -> min, ``_max`` -> max.
  Strips suffixes from result keys. Ignores unsuffixed keys.

  Raises ``ValueError`` if the same base name has different suffixes
  (e.g., both ``x_sum`` and ``x_avg``).

  Returns ``(aggregated_metrics, weights)`` where weights are per-agent
  sample counts from the latest evaluation stage's ``n`` key.

  Example::

    from ifed import aggregate_metrics, derive_classification, weighted_fedavg

    def aggregate(agent_states):
      metrics, weights = aggregate_metrics(
        [s.metrics for s in agent_states],
        derive=derive_classification,
      )
      return AgentState(
        params=weighted_fedavg([s.params for s in agent_states], weights),
        metrics=metrics,
      )
  """
  ...


def weighted_fedavg(
    param_dicts: list[dict[str, torch.Tensor]],
    weights: list[float],
) -> dict[str, torch.Tensor]:
  """Weighted federated averaging of model parameters.

  Normalizes ``weights`` to sum to 1, then returns a weighted sum of
  the parameter dicts.

  Example::

    metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
    params = weighted_fedavg([s.params for s in agent_states], weights)
  """
  ...
