import math
import torch
import torch.nn as nn
import pytest
from typing import Dict
from ifed.config import EvalContext
from ifed.metrics import (
  Metrics, BinaryMetrics, MulticlassMetrics, RegressionMetrics,
  aggregate_metrics, derive_classification, derive_multiclass, derive_regression,
  weighted_fedavg,
)


# --- Metrics base ---

def test_track_avg():
  m = Metrics()
  m.track_avg("auc", 0.8, EvalContext(4))
  m.track_avg("auc", 0.9, EvalContext(4))
  result = m.collect()
  assert result["after_train_auc_avg"] == pytest.approx(0.85)


def test_track_sum():
  m = Metrics()
  m.track_sum("count", 10.0, EvalContext(1))
  m.track_sum("count", 5.0, EvalContext(1))
  result = m.collect()
  assert result["before_train_count_sum"] == 15.0


def test_track_min():
  m = Metrics()
  m.track_min("loss", 0.5, EvalContext(4))
  m.track_min("loss", 0.3, EvalContext(4))
  m.track_min("loss", 0.7, EvalContext(4))
  result = m.collect()
  assert result["after_train_loss_min"] == pytest.approx(0.3)


def test_track_max():
  m = Metrics()
  m.track_max("grad", 1.0, EvalContext(4))
  m.track_max("grad", 3.0, EvalContext(4))
  m.track_max("grad", 2.0, EvalContext(4))
  result = m.collect()
  assert result["after_train_grad_max"] == pytest.approx(3.0)


def test_collect_multiple_stages():
  m = Metrics()
  m.track_avg("mse", 0.1, EvalContext(1))
  m.track_avg("mse", 0.05, EvalContext(4))
  result = m.collect()
  assert "before_train_mse_avg" in result
  assert "after_train_mse_avg" in result


def test_track_with_epoch():
  m = Metrics()
  m.track_avg("loss", 0.5, EvalContext(2, 0))
  m.track_avg("loss", 0.3, EvalContext(2, 1))
  result = m.collect()
  assert result["after_epoch_0_loss_avg"] == pytest.approx(0.5)
  assert result["after_epoch_1_loss_avg"] == pytest.approx(0.3)


def test_epoch_ignored_for_non_after_epoch():
  m = Metrics()
  m.track_avg("loss", 0.5, EvalContext(1, 0))
  m.track_avg("loss", 0.3, EvalContext(4, 0))
  result = m.collect()
  assert "before_train_loss_avg" in result
  assert "after_train_loss_avg" in result


def test_collect_empty():
  m = Metrics()
  assert m.collect() == {}


def test_metrics_torchscript():
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = Metrics()
      self.fc = nn.Linear(2, 1)

    @torch.jit.export
    def eval_step(self, value: float, stage: int) -> None:
      self.metrics.track_avg("mse", value, EvalContext(stage))

    @torch.jit.export
    def dump(self) -> Dict[str, float]:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x)

  m = torch.jit.script(Model())
  m.eval_step(0.5, 1)
  m.eval_step(0.3, 1)
  result = m.dump()
  assert result["before_train_mse_avg"] == pytest.approx(0.4)


# --- BinaryMetrics ---

def test_update_accumulates_confusion_matrix():
  m = BinaryMetrics()
  logits = torch.tensor([10.0, -10.0, 10.0, -10.0])
  targets = torch.tensor([1.0, 0.0, 0.0, 1.0])
  m.update(logits, targets, EvalContext(1))
  result = m.collect()
  assert result["before_train_tp_sum"] == 1.0
  assert result["before_train_tn_sum"] == 1.0
  assert result["before_train_fp_sum"] == 1.0
  assert result["before_train_fn_sum"] == 1.0
  assert result["before_train_n_sum"] == 4.0


def test_update_multiple_batches():
  m = BinaryMetrics()
  m.update(torch.tensor([10.0, 10.0]), torch.tensor([1.0, 1.0]), EvalContext(4))
  m.update(torch.tensor([10.0, -10.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result = m.collect()
  assert result["after_train_tp_sum"] == 3.0
  assert result["after_train_tn_sum"] == 1.0
  assert result["after_train_n_sum"] == 4.0


def test_collect_skips_unused_stages():
  m = BinaryMetrics()
  m.update(torch.tensor([1.0]), torch.tensor([1.0]), EvalContext(4))
  result = m.collect()
  assert "after_train_n_sum" in result
  assert "before_train_n_sum" not in result


def test_track_avg_no_stage():
  m = BinaryMetrics()
  m.track_avg("train_loss", 0.5, EvalContext(0))
  m.track_avg("train_loss", 0.3, EvalContext(0))
  result = m.collect()
  assert result["train_loss_avg"] == pytest.approx(0.4)


def test_collect_without_tracked():
  m = BinaryMetrics()
  m.update(torch.tensor([1.0]), torch.tensor([1.0]), EvalContext(1))
  result = m.collect()
  assert "train_loss_avg" not in result


def test_binary_with_custom_tracking():
  m = BinaryMetrics()
  m.update(torch.tensor([10.0, -10.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  m.track_avg("auc", 0.9, EvalContext(4))
  result = m.collect()
  assert "after_train_tp_sum" in result
  assert result["after_train_auc_avg"] == pytest.approx(0.9)


def test_binary_torchscript():
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = BinaryMetrics()
      self.fc = nn.Linear(2, 1)

    @torch.jit.export
    def evaluate(self, output: torch.Tensor, target: torch.Tensor, stage: int) -> None:
      self.metrics.update(output, target, EvalContext(stage))

    @torch.jit.export
    def dump(self) -> Dict[str, float]:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x).squeeze(1)

  m = torch.jit.script(Model())
  out = m(torch.randn(4, 2))
  m.evaluate(out, torch.tensor([1.0, 0.0, 1.0, 0.0]), 1)
  result = m.dump()
  assert "before_train_n_sum" in result
  assert result["before_train_n_sum"] == 4.0


# --- derive_classification ---

def test_derive_classification():
  raw = {
    "after_train_tp": 8.0, "after_train_fp": 2.0,
    "after_train_tn": 5.0, "after_train_fn": 1.0,
    "after_train_n": 16.0,
  }
  result = derive_classification(raw)
  assert result["after_train_precision"] == pytest.approx(0.8)
  assert result["after_train_recall"] == pytest.approx(8.0 / 9.0)
  assert result["after_train_accuracy"] == pytest.approx(13.0 / 16.0)


def test_derive_classification_rates():
  raw = {
    "after_train_tp": 8.0, "after_train_fp": 2.0,
    "after_train_tn": 5.0, "after_train_fn": 1.0,
    "after_train_n": 16.0,
  }
  result = derive_classification(raw)
  assert result["after_train_fpr"] == pytest.approx(2.0 / 7.0)  # fp / (fp + tn)
  assert result["after_train_fnr"] == pytest.approx(1.0 / 9.0)  # fn / (fn + tp)
  assert result["after_train_tnr"] == pytest.approx(5.0 / 7.0)  # tn / (tn + fp)
  assert result["after_train_recall"] + result["after_train_fnr"] == pytest.approx(1.0)  # recall is tpr
  assert result["after_train_fpr"] + result["after_train_tnr"] == pytest.approx(1.0)
  assert "after_train_tpr" not in result  # tpr would duplicate recall


def test_derive_classification_no_positives():
  raw = {"after_train_tp": 0.0, "after_train_fp": 0.0,
         "after_train_tn": 10.0, "after_train_fn": 0.0,
         "after_train_n": 10.0}
  result = derive_classification(raw)
  assert result["after_train_precision"] == 0.0
  assert result["after_train_recall"] == 0.0
  assert result["after_train_f1"] == 0.0
  assert result["after_train_fnr"] == 0.0
  assert result["after_train_fpr"] == 0.0
  assert result["after_train_tnr"] == pytest.approx(1.0)  # tn / (tn + fp), all negatives correct


def test_derive_classification_skips_missing_stages():
  result = derive_classification({"some_key": 1.0})
  assert "before_train_precision" not in result


# --- BinaryMetrics ROC-AUC / PR-AUC (auc_bins) ---

def test_auc_histogram_counts_all_samples():
  m = BinaryMetrics(auc_bins=10)
  logits = torch.tensor([5.0, 3.0, -3.0, -5.0])
  targets = torch.tensor([1.0, 1.0, 0.0, 0.0])
  m.update(logits, targets, EvalContext(4))
  result = m.collect()
  pos = sum(v for k, v in result.items() if "roc_pos" in k)
  neg = sum(v for k, v in result.items() if "roc_neg" in k)
  assert pos == 2.0
  assert neg == 2.0
  # confusion matrix from BinaryMetrics is still tracked
  assert result["after_train_n_sum"] == 4.0
  assert result["after_train_tp_sum"] == 2.0


def test_auc_histogram_bins_by_probability():
  m = BinaryMetrics(auc_bins=10)
  # sigmoid(5) ~ 0.993 -> bin 9; sigmoid(-5) ~ 0.0067 -> bin 0
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result = m.collect()
  assert result["after_train_roc_pos_9_sum"] == 1.0
  assert result["after_train_roc_neg_0_sum"] == 1.0


def test_auc_torchscript():
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = BinaryMetrics(auc_bins=16)
      self.fc = nn.Linear(2, 1)

    @torch.jit.export
    def evaluate(self, output: torch.Tensor, target: torch.Tensor, stage: int) -> None:
      self.metrics.update(output, target, EvalContext(stage))

    @torch.jit.export
    def dump(self) -> Dict[str, float]:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x).squeeze(1)

  m = torch.jit.script(Model())
  out = m(torch.randn(8, 2))
  m.evaluate(out, torch.tensor([1.0, 0.0, 1.0, 0.0, 1.0, 0.0, 1.0, 0.0]), 4)
  result = m.dump()
  assert result["after_train_n_sum"] == 8.0
  assert len([k for k in result if "roc_pos" in k]) == 16


def _strip_sum(metrics):
  # Mirror what aggregate_metrics does for a single agent: drop the reduction suffix.
  return {(k[:-4] if k.endswith("_sum") else k): v for k, v in metrics.items()}


def _derive_via(logits, targets, bins=100, stage=4):
  m = BinaryMetrics(auc_bins=bins)
  m.update(torch.tensor(logits), torch.tensor(targets), EvalContext(stage))
  return derive_classification(_strip_sum(m.collect()))


def _auc_via_derive(logits, targets, bins=100, stage=4):
  prefix = {1: "before_train", 4: "after_train"}[stage]
  return _derive_via(logits, targets, bins, stage)[prefix + "_roc_auc"]


def test_derive_roc_auc_perfect_separation():
  auc = _auc_via_derive([6.0, 4.0, 3.0, -3.0, -4.0, -6.0],
                        [1.0, 1.0, 1.0, 0.0, 0.0, 0.0])
  assert auc == pytest.approx(1.0)


def test_derive_roc_auc_inverted():
  auc = _auc_via_derive([6.0, 4.0, 3.0, -3.0, -4.0, -6.0],
                        [0.0, 0.0, 0.0, 1.0, 1.0, 1.0])
  assert auc == pytest.approx(0.0)


def test_derive_roc_auc_single_class():
  auc = _auc_via_derive([1.0, 2.0, 3.0], [1.0, 1.0, 1.0])
  assert auc == 0.0


def test_derive_roc_auc_matches_mann_whitney():
  torch.manual_seed(7)
  logits = (torch.randn(400) * 1.5).tolist()
  targets = [1.0 if torch.sigmoid(torch.tensor(x * 0.8)).item() > 0.5 else 0.0 for x in logits]
  # Exact AUC via Mann-Whitney U with average ranks for ties.
  order = sorted(range(len(logits)), key=lambda i: logits[i])
  ranks = [0.0] * len(logits)
  i = 0
  while i < len(logits):
    j = i
    while j + 1 < len(logits) and logits[order[j + 1]] == logits[order[i]]:
      j += 1
    avg = (i + j) / 2.0 + 1.0
    for k in range(i, j + 1):
      ranks[order[k]] = avg
    i = j + 1
  p = sum(1 for t in targets if t > 0.5)
  n = len(targets) - p
  sum_pos = sum(ranks[i] for i in range(len(targets)) if targets[i] > 0.5)
  exact = (sum_pos - p * (p + 1) / 2.0) / (p * n)
  auc = _auc_via_derive(logits, targets, bins=500)
  assert auc == pytest.approx(exact, abs=2e-3)


def test_derive_pr_auc_perfect_separation():
  pr = _derive_via([6.0, 4.0, 3.0, -3.0, -4.0, -6.0],
                   [1.0, 1.0, 1.0, 0.0, 0.0, 0.0])["after_train_pr_auc"]
  assert pr == pytest.approx(1.0)


def test_derive_pr_auc_single_class():
  pr = _derive_via([1.0, 2.0, 3.0], [1.0, 1.0, 1.0])["after_train_pr_auc"]
  assert pr == 0.0


def test_derive_pr_auc_matches_average_precision():
  torch.manual_seed(9)
  logits = (torch.randn(400) * 1.5).tolist()
  targets = [1.0 if torch.sigmoid(torch.tensor(x * 0.9)).item() > torch.rand(1).item() else 0.0
             for x in logits]
  # Exact average precision (sklearn-style step function with tie grouping).
  pairs = sorted(zip(logits, targets), key=lambda x: -x[0])
  total_pos = sum(1 for _, t in pairs if t > 0.5)
  ap = tp = fp = prev_recall = 0.0
  i = 0
  while i < len(pairs):
    j = i
    while j + 1 < len(pairs) and pairs[j + 1][0] == pairs[i][0]:
      j += 1
    for k in range(i, j + 1):
      if pairs[k][1] > 0.5:
        tp += 1
      else:
        fp += 1
    recall, precision = tp / total_pos, tp / (tp + fp)
    ap += (recall - prev_recall) * precision
    prev_recall = recall
    i = j + 1
  pr = _derive_via(logits, targets, bins=500)["after_train_pr_auc"]
  assert pr == pytest.approx(ap, abs=2e-3)


def test_derive_strips_raw_histogram():
  derived = _derive_via([5.0, -5.0, 3.0, -3.0], [1.0, 0.0, 1.0, 0.0], bins=20)
  assert "after_train_roc_auc" in derived
  assert "after_train_pr_auc" in derived
  assert not any("roc_pos" in k or "roc_neg" in k for k in derived)  # bins dropped from output


def test_aggregate_auc_across_agents():
  # Two agents, disjoint score ranges; pooled AUC differs from per-agent average.
  a = BinaryMetrics(auc_bins=100)
  a.update(torch.tensor([5.0, -1.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  b = BinaryMetrics(auc_bins=100)
  b.update(torch.tensor([1.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result, weights = aggregate_metrics([a.collect(), b.collect()], derive=derive_classification)
  assert result["after_train_roc_auc"] == pytest.approx(1.0)  # every positive outranks every negative
  assert result["after_train_pr_auc"] == pytest.approx(1.0)
  assert not any("roc_pos" in k or "roc_neg" in k for k in result)  # raw bins not surfaced
  assert weights == [2.0, 2.0]


def test_plain_binary_metrics_has_no_roc_auc():
  m = BinaryMetrics()
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result, _ = aggregate_metrics([m.collect()], derive=derive_classification)
  assert "after_train_roc_auc" not in result
  assert "after_train_pr_auc" not in result
  assert "after_train_accuracy" in result


# --- derive_classification operating-point tuning (target_tpr) ---

def test_derive_threshold_at_tpr_perfect_separation():
  m = BinaryMetrics(auc_bins=100)
  m.update(torch.tensor([6.0, 4.0, 3.0, -3.0, -4.0, -6.0]),
           torch.tensor([1.0, 1.0, 1.0, 0.0, 0.0, 0.0]), EvalContext(4))
  result = derive_classification(_strip_sum(m.collect()), target_tpr=0.95)
  assert result["after_train_tuned_tpr"] == pytest.approx(1.0)   # all positives kept
  assert result["after_train_tuned_fpr"] == pytest.approx(0.0)   # no negatives leak through
  # lowest positive sigmoid(3) ≈ 0.953 → bin 95; threshold returned as that bin's logit
  assert result["after_train_tuned_threshold"] == pytest.approx(math.log(0.95 / 0.05), abs=1e-6)


def test_derive_threshold_at_tpr_recall_fpr_tradeoff():
  # positives at logits 2,2,-1; negatives at 1,-2,-2 — overlapping near the middle bin
  logits = [2.0, 2.0, -1.0, 1.0, -2.0, -2.0]
  targets = [1.0, 1.0, 1.0, 0.0, 0.0, 0.0]
  m = BinaryMetrics(auc_bins=100)
  m.update(torch.tensor(logits), torch.tensor(targets), EvalContext(4))
  raw = _strip_sum(m.collect())
  strict = derive_classification(raw, target_tpr=0.95)  # must keep all 3 positives
  loose = derive_classification(raw, target_tpr=0.6)    # 2 of 3 positives suffice
  assert strict["after_train_tuned_tpr"] >= 0.95
  assert loose["after_train_tuned_tpr"] >= 0.6
  # demanding higher recall forces a lower threshold and admits no fewer false positives
  assert strict["after_train_tuned_threshold"] < loose["after_train_tuned_threshold"]
  assert strict["after_train_tuned_fpr"] >= loose["after_train_tuned_fpr"]


def test_derive_no_tuning_without_target():
  m = BinaryMetrics(auc_bins=50)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result = derive_classification(_strip_sum(m.collect()))
  assert not any(k.endswith("_tuned_threshold") or k.endswith("_tuned_tpr") for k in result)


def test_derive_no_tuning_without_histogram():
  # target_tpr requested but no auc_bins histogram → nothing to tune on
  raw = {"after_train_tp": 8.0, "after_train_fp": 2.0,
         "after_train_tn": 5.0, "after_train_fn": 1.0, "after_train_n": 16.0}
  result = derive_classification(raw, target_tpr=0.95)
  assert "after_train_tuned_threshold" not in result


def test_derive_tuning_drops_histogram_via_aggregate():
  a = BinaryMetrics(auc_bins=100)
  a.update(torch.tensor([5.0, -1.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  b = BinaryMetrics(auc_bins=100)
  b.update(torch.tensor([1.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result, _ = aggregate_metrics(
    [a.collect(), b.collect()],
    derive=lambda m: derive_classification(m, target_tpr=0.95),
  )
  assert result["after_train_tuned_tpr"] >= 0.95
  assert not any("roc_pos" in k or "roc_neg" in k for k in result)  # histogram still dropped


# --- aggregate_metrics ---

def test_aggregate_sum():
  m1 = {"after_train_tp_sum": 5.0}
  m2 = {"after_train_tp_sum": 3.0}
  result, _ = aggregate_metrics([m1, m2])
  assert result["after_train_tp"] == 8.0


def test_aggregate_avg():
  m1 = {"after_train_auc_avg": 0.8}
  m2 = {"after_train_auc_avg": 0.9}
  result, _ = aggregate_metrics([m1, m2])
  assert result["after_train_auc"] == pytest.approx(0.85)


def test_aggregate_min():
  m1 = {"after_train_loss_min": 0.3}
  m2 = {"after_train_loss_min": 0.1}
  result, _ = aggregate_metrics([m1, m2])
  assert result["after_train_loss"] == pytest.approx(0.1)


def test_aggregate_max():
  m1 = {"after_train_grad_max": 2.0}
  m2 = {"after_train_grad_max": 5.0}
  result, _ = aggregate_metrics([m1, m2])
  assert result["after_train_grad"] == pytest.approx(5.0)


def test_aggregate_collision():
  m1 = {"x_sum": 1.0, "x_avg": 2.0}
  with pytest.raises(ValueError, match="conflicting reductions"):
    aggregate_metrics([m1])


def test_aggregate_with_derive():
  m1 = {"after_train_tp_sum": 10.0, "after_train_fp_sum": 2.0,
         "after_train_tn_sum": 5.0, "after_train_fn_sum": 3.0,
         "after_train_n_sum": 20.0}
  m2 = {"after_train_tp_sum": 5.0, "after_train_fp_sum": 1.0,
         "after_train_tn_sum": 3.0, "after_train_fn_sum": 1.0,
         "after_train_n_sum": 10.0}
  result, weights = aggregate_metrics([m1, m2], derive=derive_classification)
  assert result["after_train_tp"] == 15.0
  assert result["after_train_precision"] == pytest.approx(15.0 / 18.0)
  assert weights == [20.0, 10.0]


def test_aggregate_empty():
  result, weights = aggregate_metrics([{}, {}])
  assert result == {}
  assert weights == [1.0, 1.0]


def test_aggregate_weights_from_latest_stage():
  m1 = {"before_train_n_sum": 10.0, "after_train_n_sum": 20.0}
  m2 = {"before_train_n_sum": 10.0, "after_train_n_sum": 30.0}
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [20.0, 30.0]


def test_aggregate_weights_from_per_epoch_n():
  # n tracked at AFTER_EPOCH is epoch-indexed (after_epoch_{i}_n); the aggregator
  # must still derive FedAvg weights from it instead of falling back to uniform.
  m1 = {"after_epoch_0_n_sum": 8.0, "after_epoch_1_n_sum": 8.0}
  m2 = {"after_epoch_0_n_sum": 12.0, "after_epoch_1_n_sum": 12.0}
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [8.0, 12.0]


def test_aggregate_strips_suffixes():
  m = {"x_sum": 5.0, "y_avg": 0.5}
  result, _ = aggregate_metrics([m])
  assert "x" in result
  assert "y" in result
  assert "x_sum" not in result
  assert "y_avg" not in result


# --- weighted_fedavg ---

def test_weighted_fedavg_uniform():
  p1 = {"w": torch.tensor([1.0, 2.0])}
  p2 = {"w": torch.tensor([3.0, 4.0])}
  result = weighted_fedavg([p1, p2], [1.0, 1.0])
  assert torch.allclose(result["w"], torch.tensor([2.0, 3.0]))


def test_weighted_fedavg_weighted():
  p1 = {"w": torch.tensor([0.0])}
  p2 = {"w": torch.tensor([10.0])}
  result = weighted_fedavg([p1, p2], [1.0, 3.0])
  assert torch.allclose(result["w"], torch.tensor([7.5]))


def test_weighted_fedavg_single():
  p = {"a": torch.tensor([5.0])}
  result = weighted_fedavg([p], [1.0])
  assert torch.allclose(result["a"], torch.tensor([5.0]))


# --- MulticlassMetrics ---

def test_multiclass_update():
  m = MulticlassMetrics(num_classes=3)
  logits = torch.tensor([[10.0, 0.0, 0.0], [0.0, 10.0, 0.0], [0.0, 0.0, 10.0], [10.0, 0.0, 0.0]])
  targets = torch.tensor([0, 1, 2, 1])
  m.update(logits, targets, EvalContext(4))
  result = m.collect()
  assert result["after_train_n_sum"] == 4.0
  assert result["after_train_correct_sum"] == 3.0
  assert result["after_train_tp_0_sum"] == 1.0
  assert result["after_train_fp_0_sum"] == 1.0
  assert result["after_train_fn_1_sum"] == 1.0


def test_multiclass_multiple_batches():
  m = MulticlassMetrics(num_classes=2)
  m.update(torch.tensor([[10.0, 0.0], [0.0, 10.0]]), torch.tensor([0, 1]), EvalContext(1))
  m.update(torch.tensor([[0.0, 10.0], [10.0, 0.0]]), torch.tensor([0, 0]), EvalContext(1))
  result = m.collect()
  assert result["before_train_n_sum"] == 4.0
  assert result["before_train_correct_sum"] == 3.0


def test_multiclass_torchscript():
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = MulticlassMetrics(num_classes=3)
      self.fc = nn.Linear(4, 3)

    @torch.jit.export
    def evaluate(self, output: torch.Tensor, target: torch.Tensor, stage: int) -> None:
      self.metrics.update(output, target, EvalContext(stage))

    @torch.jit.export
    def dump(self) -> Dict[str, float]:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x)

  m = torch.jit.script(Model())
  out = m(torch.randn(6, 4))
  m.evaluate(out, torch.tensor([0, 1, 2, 0, 1, 2]), 4)
  result = m.dump()
  assert result["after_train_n_sum"] == 6.0


def test_multiclass_with_custom_tracking():
  m = MulticlassMetrics(num_classes=2)
  m.update(torch.tensor([[10.0, 0.0], [0.0, 10.0]]), torch.tensor([0, 1]), EvalContext(4))
  m.track_avg("top2_acc", 1.0, EvalContext(4))
  result = m.collect()
  assert "after_train_tp_0_sum" in result
  assert result["after_train_top2_acc_avg"] == pytest.approx(1.0)


# --- derive_multiclass ---

def test_derive_multiclass():
  raw = {
    "after_train_n": 10.0, "after_train_correct": 8.0,
    "after_train_tp_0": 4.0, "after_train_fp_0": 1.0, "after_train_fn_0": 0.0,
    "after_train_tp_1": 4.0, "after_train_fp_1": 1.0, "after_train_fn_1": 0.0,
  }
  result = derive_multiclass(2)(raw)
  assert result["after_train_accuracy"] == pytest.approx(0.8)
  assert result["after_train_precision_0"] == pytest.approx(0.8)
  assert result["after_train_precision_1"] == pytest.approx(0.8)
  assert result["after_train_macro_precision"] == pytest.approx(0.8)
  assert result["after_train_macro_recall"] == pytest.approx(1.0)


def test_derive_multiclass_empty_class():
  raw = {
    "after_train_n": 5.0, "after_train_correct": 5.0,
    "after_train_tp_0": 5.0, "after_train_fp_0": 0.0, "after_train_fn_0": 0.0,
    "after_train_tp_1": 0.0, "after_train_fp_1": 0.0, "after_train_fn_1": 0.0,
  }
  result = derive_multiclass(2)(raw)
  assert result["after_train_precision_1"] == 0.0
  assert result["after_train_macro_precision"] == pytest.approx(1.0)


def test_derive_multiclass_skips_missing():
  result = derive_multiclass(3)({"some_key": 1.0})
  assert "before_train_accuracy" not in result


# --- RegressionMetrics ---

def test_regression_update():
  m = RegressionMetrics()
  predictions = torch.tensor([1.0, 2.0, 3.0])
  targets = torch.tensor([1.5, 2.5, 2.5])
  m.update(predictions, targets, EvalContext(4))
  result = m.collect()
  assert result["after_train_n_sum"] == 3.0
  assert result["after_train_se_sum"] == pytest.approx(0.75)
  assert result["after_train_ae_sum"] == pytest.approx(1.5)


def test_regression_multiple_batches():
  m = RegressionMetrics()
  m.update(torch.tensor([1.0]), torch.tensor([2.0]), EvalContext(1))
  m.update(torch.tensor([3.0]), torch.tensor([3.0]), EvalContext(1))
  result = m.collect()
  assert result["before_train_n_sum"] == 2.0
  assert result["before_train_se_sum"] == pytest.approx(1.0)
  assert result["before_train_ae_sum"] == pytest.approx(1.0)


def test_regression_torchscript():
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = RegressionMetrics()
      self.fc = nn.Linear(2, 1)

    @torch.jit.export
    def evaluate(self, output: torch.Tensor, target: torch.Tensor, stage: int) -> None:
      self.metrics.update(output, target, EvalContext(stage))

    @torch.jit.export
    def dump(self) -> Dict[str, float]:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x).squeeze(1)

  m = torch.jit.script(Model())
  out = m(torch.randn(4, 2))
  m.evaluate(out, torch.randn(4), 4)
  result = m.dump()
  assert result["after_train_n_sum"] == 4.0


# --- derive_regression ---

def test_derive_regression():
  raw = {
    "after_train_n": 4.0,
    "after_train_se": 2.0,
    "after_train_ae": 2.0,
    "after_train_target_sum": 10.0,
    "after_train_target_sq_sum": 30.0,
  }
  result = derive_regression(raw)
  assert result["after_train_mse"] == pytest.approx(0.5)
  assert result["after_train_mae"] == pytest.approx(0.5)
  ss_tot = 30.0 - 100.0 / 4.0
  assert result["after_train_r2"] == pytest.approx(1.0 - 2.0 / ss_tot)


def test_derive_regression_low_error():
  raw = {"after_train_n": 4.0, "after_train_se": 0.04, "after_train_ae": 0.4,
         "after_train_target_sum": 10.0, "after_train_target_sq_sum": 30.0}
  result = derive_regression(raw)
  assert result["after_train_mse"] == pytest.approx(0.01)
  assert result["after_train_mae"] == pytest.approx(0.1)
  ss_tot = 30.0 - 100.0 / 4.0
  assert result["after_train_r2"] == pytest.approx(1.0 - 0.04 / ss_tot)


def test_derive_regression_constant_target():
  raw = {"after_train_n": 3.0, "after_train_se": 1.5, "after_train_ae": 1.5,
         "after_train_target_sum": 6.0, "after_train_target_sq_sum": 12.0}
  result = derive_regression(raw)
  assert result["after_train_mse"] == pytest.approx(0.5)
  assert result["after_train_r2"] == pytest.approx(0.0)


def test_derive_regression_skips_missing():
  result = derive_regression({"some_key": 1.0})
  assert "before_train_mse" not in result
