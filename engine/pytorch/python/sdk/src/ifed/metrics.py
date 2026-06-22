import math
from typing import Callable, Dict, Optional

import torch
import torch.nn as nn

from ifed.config import EvalContext


_SUFFIXES = ("_avg", "_sum", "_min", "_max")


def _stage_prefix(ctx: EvalContext) -> str:
  if ctx.stage == 1:
    return "before_train_"
  elif ctx.stage == 2:
    if ctx.epoch >= 0:
      return "after_epoch_" + str(ctx.epoch) + "_"
    return "after_epoch_"
  elif ctx.stage == 4:
    return "after_train_"
  return ""


class Metrics(nn.Module):
  """Generic TorchScript-compatible metrics accumulator with ``track_avg``/``track_sum``/``track_min``/``track_max``."""
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]

  def __init__(self):
    super().__init__()
    self._sums: Dict[str, float] = {}
    self._counts: Dict[str, float] = {}
    self._mins: Dict[str, float] = {}
    self._maxs: Dict[str, float] = {}

  def track_avg(self, name: str, value: float, ctx: EvalContext) -> None:
    key = _stage_prefix(ctx) + name + "_avg"
    if key in self._sums:
      self._sums[key] = self._sums[key] + value
      self._counts[key] = self._counts[key] + 1.0
    else:
      self._sums[key] = value
      self._counts[key] = 1.0

  def track_sum(self, name: str, value: float, ctx: EvalContext) -> None:
    key = _stage_prefix(ctx) + name + "_sum"
    if key in self._sums:
      self._sums[key] = self._sums[key] + value
    else:
      self._sums[key] = value

  def track_min(self, name: str, value: float, ctx: EvalContext) -> None:
    key = _stage_prefix(ctx) + name + "_min"
    if key in self._mins:
      if value < self._mins[key]:
        self._mins[key] = value
    else:
      self._mins[key] = value

  def track_max(self, name: str, value: float, ctx: EvalContext) -> None:
    key = _stage_prefix(ctx) + name + "_max"
    if key in self._maxs:
      if value > self._maxs[key]:
        self._maxs[key] = value
    else:
      self._maxs[key] = value

  def _collect_tracked(self, out: Dict[str, float]) -> None:
    for key in self._sums:
      if key in self._counts:
        out[key] = self._sums[key] / self._counts[key]
      else:
        out[key] = self._sums[key]
    for key in self._mins:
      out[key] = self._mins[key]
    for key in self._maxs:
      out[key] = self._maxs[key]

  def collect(self) -> Dict[str, float]:
    result: Dict[str, float] = {}
    self._collect_tracked(result)
    return result


class BinaryMetrics(Metrics):
  """Binary classification metrics: confusion matrix via ``update()`` plus generic tracking from ``Metrics``.

  With ``auc_bins > 0``, ``update()`` also accumulates a per-bin histogram of
  positives/negatives over ``sigmoid(logit)``. The histogram sums across agents,
  so ``derive_classification`` adds pooled ``roc_auc`` and ``pr_auc`` (and drops
  the raw bins). Default ``auc_bins=0`` tracks only the confusion matrix.
  """
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]
  auc_bins: int

  def __init__(self, threshold: float = 0.0, auc_bins: int = 0):
    super().__init__()
    self.threshold = threshold
    self.auc_bins = auc_bins

  def update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    pred = (logits > self.threshold).float()
    n = float(targets.numel())
    self.track_sum("n", n, ctx)
    self.track_sum("tp", float(((pred == 1) & (targets == 1)).sum().item()), ctx)
    self.track_sum("fp", float(((pred == 1) & (targets == 0)).sum().item()), ctx)
    self.track_sum("tn", float(((pred == 0) & (targets == 0)).sum().item()), ctx)
    self.track_sum("fn", float(((pred == 0) & (targets == 1)).sum().item()), ctx)
    if self.auc_bins > 0:
      probs = torch.sigmoid(logits).flatten()
      targ = targets.flatten()
      pos = targ > 0.5
      neg = targ <= 0.5
      for j in range(self.auc_bins):
        lo = float(j) / float(self.auc_bins)
        if j == self.auc_bins - 1:
          in_bin = probs >= lo
        else:
          in_bin = (probs >= lo) & (probs < float(j + 1) / float(self.auc_bins))
        self.track_sum("roc_pos_" + str(j), float((in_bin & pos).sum().item()), ctx)
        self.track_sum("roc_neg_" + str(j), float((in_bin & neg).sum().item()), ctx)


class MulticlassMetrics(Metrics):
  """Multiclass classification metrics: per-class TP/FP/FN via ``update()`` plus generic tracking from ``Metrics``."""
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]

  def __init__(self, num_classes: int):
    super().__init__()
    self.num_classes = num_classes

  def update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    pred = logits.argmax(dim=1)
    n = float(targets.numel())
    correct = float((pred == targets).sum().item())
    self.track_sum("n", n, ctx)
    self.track_sum("correct", correct, ctx)
    for c in range(self.num_classes):
      self.track_sum("tp_" + str(c), float(((pred == c) & (targets == c)).sum().item()), ctx)
      self.track_sum("fp_" + str(c), float(((pred == c) & (targets != c)).sum().item()), ctx)
      self.track_sum("fn_" + str(c), float(((pred != c) & (targets == c)).sum().item()), ctx)


class RegressionMetrics(Metrics):
  """Regression metrics: squared/absolute error via ``update()`` plus generic tracking from ``Metrics``."""
  _sums: Dict[str, float]
  _counts: Dict[str, float]
  _mins: Dict[str, float]
  _maxs: Dict[str, float]

  def update(self, predictions: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None:
    diff = predictions - targets
    n = float(targets.numel())
    self.track_sum("n", n, ctx)
    self.track_sum("se", float((diff ** 2).sum().item()), ctx)
    self.track_sum("ae", float(diff.abs().sum().item()), ctx)
    self.track_sum("target_sum", float(targets.sum().item()), ctx)
    self.track_sum("target_sq_sum", float((targets ** 2).sum().item()), ctx)


def _precision_recall_f1(tp: float, fp: float, fn: float) -> tuple[float, float, float]:
  precision = tp / (tp + fp) if (tp + fp) > 0 else 0.0
  recall = tp / (tp + fn) if (tp + fn) > 0 else 0.0
  f1 = 2 * precision * recall / (precision + recall) if (precision + recall) > 0 else 0.0
  return precision, recall, f1


def _prefixes_with(metrics: dict[str, float], marker: str) -> list[str]:
  suffix = "_" + marker
  return sorted({k[: -len(suffix)] for k in metrics if k.endswith(suffix)})


def _roc_bin_count(metrics: dict[str, float], prefix: str) -> int:
  j = 0
  while prefix + "_roc_pos_" + str(j) in metrics:
    j += 1
  return j


def _roc_auc(metrics: dict[str, float], prefix: str, bins: int) -> float:
  # Trapezoidal ROC AUC over the pooled per-bin histogram, threshold sweeping high→low.
  total_pos = sum(metrics.get(prefix + "_roc_pos_" + str(j), 0.0) for j in range(bins))
  total_neg = sum(metrics.get(prefix + "_roc_neg_" + str(j), 0.0) for j in range(bins))
  if total_pos == 0.0 or total_neg == 0.0:
    return 0.0
  tp, fp, prev_fpr, prev_tpr, auc = 0.0, 0.0, 0.0, 0.0, 0.0
  for k in range(bins - 1, -1, -1):
    tp += metrics.get(prefix + "_roc_pos_" + str(k), 0.0)
    fp += metrics.get(prefix + "_roc_neg_" + str(k), 0.0)
    tpr, fpr = tp / total_pos, fp / total_neg
    auc += (fpr - prev_fpr) * (tpr + prev_tpr) / 2.0
    prev_fpr, prev_tpr = fpr, tpr
  return auc


def _pr_auc(metrics: dict[str, float], prefix: str, bins: int) -> float:
  # Average precision over the pooled per-bin histogram, threshold sweeping high→low.
  total_pos = sum(metrics.get(prefix + "_roc_pos_" + str(j), 0.0) for j in range(bins))
  total_neg = sum(metrics.get(prefix + "_roc_neg_" + str(j), 0.0) for j in range(bins))
  if total_pos == 0.0 or total_neg == 0.0:
    return 0.0
  tp, fp, prev_recall, ap = 0.0, 0.0, 0.0, 0.0
  for k in range(bins - 1, -1, -1):
    tp += metrics.get(prefix + "_roc_pos_" + str(k), 0.0)
    fp += metrics.get(prefix + "_roc_neg_" + str(k), 0.0)
    if tp + fp == 0.0:
      continue
    recall, precision = tp / total_pos, tp / (tp + fp)
    ap += (recall - prev_recall) * precision
    prev_recall = recall
  return ap


def _prob_to_logit(p: float) -> float:
  p = min(max(p, 1e-6), 1.0 - 1e-6)
  return math.log(p / (1.0 - p))


def _threshold_at_tpr(
    metrics: dict[str, float], prefix: str, bins: int, target_tpr: float,
) -> Optional[tuple[float, float, float]]:
  # Highest sigmoid-prob threshold whose pooled TPR still clears target_tpr, swept
  # high→low over the per-bin histogram. Returns (threshold_logit, tpr, fpr); the
  # logit plugs straight back into BinaryMetrics(threshold=...). None when no positives.
  pos = [metrics.get(prefix + "_roc_pos_" + str(j), 0.0) for j in range(bins)]
  neg = [metrics.get(prefix + "_roc_neg_" + str(j), 0.0) for j in range(bins)]
  total_pos, total_neg = sum(pos), sum(neg)
  if total_pos == 0.0:
    return None
  tp = fp = 0.0
  for k in range(bins - 1, -1, -1):
    tp += pos[k]
    fp += neg[k]
    tpr = tp / total_pos
    fpr = fp / total_neg if total_neg > 0 else 0.0
    if tpr >= target_tpr:
      return _prob_to_logit(float(k) / bins), tpr, fpr
  return _prob_to_logit(0.0), 1.0, 1.0


def derive_classification(
    metrics: dict[str, float], target_tpr: Optional[float] = None,
) -> dict[str, float]:
  result = dict(metrics)
  for prefix in _prefixes_with(metrics, "n"):
    n = metrics.get(prefix + "_n", 0.0)
    if n == 0.0:
      continue
    tp = metrics.get(prefix + "_tp", 0.0)
    fp = metrics.get(prefix + "_fp", 0.0)
    tn = metrics.get(prefix + "_tn", 0.0)
    fn = metrics.get(prefix + "_fn", 0.0)
    precision, recall, f1 = _precision_recall_f1(tp, fp, fn)
    result[prefix + "_accuracy"] = (tp + tn) / n
    result[prefix + "_precision"] = precision
    result[prefix + "_recall"] = recall
    result[prefix + "_f1"] = f1
    result[prefix + "_fpr"] = fp / (fp + tn) if (fp + tn) > 0 else 0.0
    result[prefix + "_fnr"] = fn / (fn + tp) if (fn + tp) > 0 else 0.0
    result[prefix + "_tnr"] = tn / (tn + fp) if (tn + fp) > 0 else 0.0
    bins = _roc_bin_count(metrics, prefix)
    if bins > 0:
      result[prefix + "_roc_auc"] = _roc_auc(metrics, prefix, bins)
      result[prefix + "_pr_auc"] = _pr_auc(metrics, prefix, bins)
      if target_tpr is not None:
        op = _threshold_at_tpr(metrics, prefix, bins, target_tpr)
        if op is not None:
          result[prefix + "_tuned_threshold"] = op[0]
          result[prefix + "_tuned_tpr"] = op[1]
          result[prefix + "_tuned_fpr"] = op[2]
      for j in range(bins):  # raw histogram is a sufficient statistic, not a user metric
        result.pop(prefix + "_roc_pos_" + str(j), None)
        result.pop(prefix + "_roc_neg_" + str(j), None)
  return result


def derive_multiclass(num_classes: int) -> Callable[[dict[str, float]], dict[str, float]]:
  def derive(metrics: dict[str, float]) -> dict[str, float]:
    result = dict(metrics)
    for prefix in _prefixes_with(metrics, "n"):
      n = metrics.get(prefix + "_n", 0.0)
      if n == 0.0:
        continue
      correct = metrics.get(prefix + "_correct", 0.0)
      result[prefix + "_accuracy"] = correct / n
      prec_sum, rec_sum, f1_sum = 0.0, 0.0, 0.0
      valid = 0
      for c in range(num_classes):
        tp = metrics.get(prefix + "_tp_" + str(c), 0.0)
        fp = metrics.get(prefix + "_fp_" + str(c), 0.0)
        fn = metrics.get(prefix + "_fn_" + str(c), 0.0)
        precision, recall, f1 = _precision_recall_f1(tp, fp, fn)
        result[prefix + "_precision_" + str(c)] = precision
        result[prefix + "_recall_" + str(c)] = recall
        result[prefix + "_f1_" + str(c)] = f1
        if (tp + fp + fn) > 0:
          prec_sum += precision
          rec_sum += recall
          f1_sum += f1
          valid += 1
      if valid > 0:
        result[prefix + "_macro_precision"] = prec_sum / valid
        result[prefix + "_macro_recall"] = rec_sum / valid
        result[prefix + "_macro_f1"] = f1_sum / valid
    return result
  return derive


def derive_regression(metrics: dict[str, float]) -> dict[str, float]:
  result = dict(metrics)
  for prefix in _prefixes_with(metrics, "n"):
    n = metrics.get(prefix + "_n", 0.0)
    if n == 0.0:
      continue
    se = metrics.get(prefix + "_se", 0.0)
    ae = metrics.get(prefix + "_ae", 0.0)
    target_sum = metrics.get(prefix + "_target_sum", 0.0)
    target_sq_sum = metrics.get(prefix + "_target_sq_sum", 0.0)
    result[prefix + "_mse"] = se / n
    result[prefix + "_mae"] = ae / n
    ss_tot = target_sq_sum - target_sum ** 2 / n
    result[prefix + "_r2"] = 1.0 - se / ss_tot if ss_tot > 0 else 0.0
  return result


def _weight_n_base(keys) -> str:
  # Sample-count base for FedAvg weights, latest stage first. AFTER_EPOCH counts
  # are epoch-indexed (after_epoch_{i}_n), so match those rather than a literal.
  if "after_train_n" in keys:
    return "after_train_n"
  epoch_ns = [
    (int(k[len("after_epoch_"):-len("_n")]), k)
    for k in keys
    if k.startswith("after_epoch_") and k.endswith("_n")
    and k[len("after_epoch_"):-len("_n")].isdigit()
  ]
  if epoch_ns:
    return max(epoch_ns)[1]
  for base in ("after_epoch_n", "before_train_n", "n"):
    if base in keys:
      return base
  return ""


def aggregate_metrics(
    metrics_list: list[dict[str, float]],
    derive: Optional[Callable[[dict[str, float]], dict[str, float]]] = None,
) -> tuple[dict[str, float], list[float]]:
  all_keys: set[str] = set()
  for m in metrics_list:
    all_keys.update(m.keys())

  base_names: dict[str, str] = {}
  for key in all_keys:
    for suffix in _SUFFIXES:
      if key.endswith(suffix):
        base = key[: -len(suffix)]
        if base in base_names and base_names[base] != suffix:
          raise ValueError(
            f"Metric '{base}' has conflicting reductions: "
            f"'{base_names[base]}' and '{suffix}'"
          )
        base_names[base] = suffix
        break

  result: dict[str, float] = {}
  for base, suffix in base_names.items():
    key = base + suffix
    if suffix == "_sum":
      result[base] = sum(m.get(key, 0.0) for m in metrics_list)
    elif suffix == "_avg":
      values = [m[key] for m in metrics_list if key in m]
      result[base] = sum(values) / len(values) if values else 0.0
    elif suffix == "_min":
      values = [m[key] for m in metrics_list if key in m]
      result[base] = min(values) if values else 0.0
    elif suffix == "_max":
      values = [m[key] for m in metrics_list if key in m]
      result[base] = max(values) if values else 0.0

  if derive is not None:
    result = derive(result)

  weight_base = _weight_n_base(result.keys())
  if weight_base:
    weights = [m.get(weight_base + "_sum", 1.0) for m in metrics_list]
  else:
    weights = [1.0] * len(metrics_list)

  return result, weights


def weighted_fedavg(
    param_dicts: list[dict[str, torch.Tensor]],
    weights: list[float],
) -> dict[str, torch.Tensor]:
  total = sum(weights) or 1.0
  w = [n / total for n in weights]
  result: dict[str, torch.Tensor] = {}
  for k in param_dicts[0]:
    acc = param_dicts[0][k] * w[0]
    for i in range(1, len(param_dicts)):
      acc = acc + param_dicts[i][k] * w[i]
    result[k] = acc
  return result
