import math
import torch
import torch.nn as nn
import pytest
from typing import Dict, List
from ifed.config import EvalContext
from ifed.metrics import (
  Metrics, BinaryMetrics, MulticlassMetrics, RegressionMetrics,
  MetricsBundle,
  aggregate_metrics, classification_metrics, multiclass_metrics, regression_metrics,
  weighted_fedavg,
)


def test_track_avg():
  m = Metrics()
  m.track_avg("auc", 0.8, EvalContext(4))
  m.track_avg("auc", 0.9, EvalContext(4))
  result = m.collect()
  assert result.scalars["after_train_auc_avg"] == pytest.approx(0.85)


def test_track_sum():
  m = Metrics()
  m.track_sum("count", 10.0, EvalContext(1))
  m.track_sum("count", 5.0, EvalContext(1))
  result = m.collect()
  assert result.scalars["before_train_count_sum"] == 15.0


def test_track_min():
  m = Metrics()
  m.track_min("loss", 0.5, EvalContext(4))
  m.track_min("loss", 0.3, EvalContext(4))
  m.track_min("loss", 0.7, EvalContext(4))
  result = m.collect()
  assert result.scalars["after_train_loss_min"] == pytest.approx(0.3)


def test_track_max():
  m = Metrics()
  m.track_max("grad", 1.0, EvalContext(4))
  m.track_max("grad", 3.0, EvalContext(4))
  m.track_max("grad", 2.0, EvalContext(4))
  result = m.collect()
  assert result.scalars["after_train_grad_max"] == pytest.approx(3.0)


def test_collect_multiple_stages():
  m = Metrics()
  m.track_avg("mse", 0.1, EvalContext(1))
  m.track_avg("mse", 0.05, EvalContext(4))
  result = m.collect()
  assert "before_train_mse_avg" in result.scalars
  assert "after_train_mse_avg" in result.scalars


def test_track_with_epoch():
  m = Metrics()
  m.track_avg("loss", 0.5, EvalContext(2, 0))
  m.track_avg("loss", 0.3, EvalContext(2, 1))
  result = m.collect()
  assert result.scalars["after_epoch_0_loss_avg"] == pytest.approx(0.5)
  assert result.scalars["after_epoch_1_loss_avg"] == pytest.approx(0.3)


def test_epoch_ignored_for_non_after_epoch():
  m = Metrics()
  m.track_avg("loss", 0.5, EvalContext(1, 0))
  m.track_avg("loss", 0.3, EvalContext(4, 0))
  result = m.collect()
  assert "before_train_loss_avg" in result.scalars
  assert "after_train_loss_avg" in result.scalars


def test_collect_empty():
  m = Metrics()
  bundle = m.collect()
  assert bundle.scalars == {}
  assert bundle.histograms == {}


def test_collect_returns_bundle():
  m = Metrics()
  m.track_avg("x", 1.0, EvalContext(4))
  bundle = m.collect()
  assert isinstance(bundle, MetricsBundle)


def test_scalar_only_accumulator_has_empty_histograms():
  m = Metrics()
  m.track_avg("v", 1.0, EvalContext(4))
  m.track_sum("c", 5.0, EvalContext(4))
  bundle = m.collect()
  assert bundle.histograms == {}


def test_track_histogram_accumulates_elementwise():
  m = Metrics()
  ctx = EvalContext(4)
  m.track_histogram("feat", [1.0, 2.0, 3.0], ctx)
  m.track_histogram("feat", [4.0, 5.0, 6.0], ctx)
  bundle = m.collect()
  assert bundle.histograms["after_train_feat"] == [5.0, 7.0, 9.0]


def test_track_histogram_stage_namespacing():
  m = Metrics()
  m.track_histogram("feat", [1.0, 2.0], EvalContext(1))
  m.track_histogram("feat", [3.0, 4.0], EvalContext(4))
  bundle = m.collect()
  assert "before_train_feat" in bundle.histograms
  assert "after_train_feat" in bundle.histograms
  assert bundle.histograms["before_train_feat"] == [1.0, 2.0]
  assert bundle.histograms["after_train_feat"] == [3.0, 4.0]


def test_track_histogram_copies_on_first_write():
  m = Metrics()
  values = [1.0, 2.0]
  m.track_histogram("h", values, EvalContext(4))
  values[0] = 99.0
  bundle = m.collect()
  assert bundle.histograms["after_train_h"][0] == 1.0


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
    def dump(self) -> MetricsBundle:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x)

  m = torch.jit.script(Model())
  m.eval_step(0.5, 1)
  m.eval_step(0.3, 1)
  result = m.dump()
  assert result.scalars["before_train_mse_avg"] == pytest.approx(0.4)


def test_update_accumulates_confusion_matrix():
  m = BinaryMetrics()
  logits = torch.tensor([10.0, -10.0, 10.0, -10.0])
  targets = torch.tensor([1.0, 0.0, 0.0, 1.0])
  m.update(logits, targets, EvalContext(1))
  result = m.collect()
  assert result.scalars["before_train_tp_sum"] == 1.0
  assert result.scalars["before_train_tn_sum"] == 1.0
  assert result.scalars["before_train_fp_sum"] == 1.0
  assert result.scalars["before_train_fn_sum"] == 1.0
  assert result.scalars["before_train_n_sum"] == 4.0


def test_update_multiple_batches():
  m = BinaryMetrics()
  m.update(torch.tensor([10.0, 10.0]), torch.tensor([1.0, 1.0]), EvalContext(4))
  m.update(torch.tensor([10.0, -10.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result = m.collect()
  assert result.scalars["after_train_tp_sum"] == 3.0
  assert result.scalars["after_train_tn_sum"] == 1.0
  assert result.scalars["after_train_n_sum"] == 4.0


def test_collect_skips_unused_stages():
  m = BinaryMetrics()
  m.update(torch.tensor([1.0]), torch.tensor([1.0]), EvalContext(4))
  result = m.collect()
  assert "after_train_n_sum" in result.scalars
  assert "before_train_n_sum" not in result.scalars


def test_track_avg_no_stage():
  m = BinaryMetrics()
  m.track_avg("train_loss", 0.5, EvalContext(0))
  m.track_avg("train_loss", 0.3, EvalContext(0))
  result = m.collect()
  assert result.scalars["train_loss_avg"] == pytest.approx(0.4)


def test_collect_without_tracked():
  m = BinaryMetrics()
  m.update(torch.tensor([1.0]), torch.tensor([1.0]), EvalContext(1))
  result = m.collect()
  assert "train_loss_avg" not in result.scalars


def test_binary_with_custom_tracking():
  m = BinaryMetrics()
  m.update(torch.tensor([10.0, -10.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  m.track_avg("auc", 0.9, EvalContext(4))
  result = m.collect()
  assert "after_train_tp_sum" in result.scalars
  assert result.scalars["after_train_auc_avg"] == pytest.approx(0.9)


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
    def dump(self) -> MetricsBundle:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x).squeeze(1)

  m = torch.jit.script(Model())
  out = m(torch.randn(4, 2))
  m.evaluate(out, torch.tensor([1.0, 0.0, 1.0, 0.0]), 1)
  result = m.dump()
  assert "before_train_n_sum" in result.scalars
  assert result.scalars["before_train_n_sum"] == 4.0


def test_auc_histogram_counts_all_samples():
  m = BinaryMetrics(auc_bins=10)
  logits = torch.tensor([5.0, 3.0, -3.0, -5.0])
  targets = torch.tensor([1.0, 1.0, 0.0, 0.0])
  m.update(logits, targets, EvalContext(4))
  result = m.collect()
  pos = sum(result.histograms["after_train_roc_pos"])
  neg = sum(result.histograms["after_train_roc_neg"])
  assert pos == 2.0
  assert neg == 2.0
  assert result.scalars["after_train_n_sum"] == 4.0
  assert result.scalars["after_train_tp_sum"] == 2.0


def test_auc_histogram_bin_length():
  bins = 10
  m = BinaryMetrics(auc_bins=bins)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result = m.collect()
  assert len(result.histograms["after_train_roc_pos"]) == bins
  assert len(result.histograms["after_train_roc_neg"]) == bins


def test_auc_histogram_bins_by_probability():
  # sigmoid(5) ~ 0.993 -> bin 9; sigmoid(-5) ~ 0.0067 -> bin 0 (10 bins)
  m = BinaryMetrics(auc_bins=10)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result = m.collect()
  assert result.histograms["after_train_roc_pos"][9] == 1.0
  assert result.histograms["after_train_roc_neg"][0] == 1.0


def test_auc_bins_zero_no_histogram_key():
  m = BinaryMetrics(auc_bins=0)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result = m.collect()
  assert "after_train_roc_pos" not in result.histograms
  assert "after_train_roc_neg" not in result.histograms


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
    def dump(self) -> MetricsBundle:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x).squeeze(1)

  m = torch.jit.script(Model())
  out = m(torch.randn(8, 2))
  m.evaluate(out, torch.tensor([1.0, 0.0, 1.0, 0.0, 1.0, 0.0, 1.0, 0.0]), 4)
  result = m.dump()
  assert result.scalars["after_train_n_sum"] == 8.0
  assert len(result.histograms["after_train_roc_pos"]) == 16
  assert len(result.histograms["after_train_roc_neg"]) == 16


def _strip_sum(bundle: MetricsBundle) -> MetricsBundle:
  stripped = {(k[:-4] if k.endswith("_sum") else k): v for k, v in bundle.scalars.items()}
  return MetricsBundle(scalars=stripped, histograms=bundle.histograms)


def _derive_via(logits, targets, bins=100, stage=4):
  m = BinaryMetrics(auc_bins=bins)
  m.update(torch.tensor(logits), torch.tensor(targets), EvalContext(stage))
  return classification_metrics(_strip_sum(m.collect()))


def _auc_via_derive(logits, targets, bins=100, stage=4):
  prefix = {1: "before_train", 4: "after_train"}[stage]
  return _derive_via(logits, targets, bins, stage).scalars[prefix + "_roc_auc"]


def test_classification_metrics():
  raw = MetricsBundle(
    scalars={
      "after_train_tp": 8.0, "after_train_fp": 2.0,
      "after_train_tn": 5.0, "after_train_fn": 1.0,
      "after_train_n": 16.0,
    },
    histograms={},
  )
  result = classification_metrics(raw)
  assert result.scalars["after_train_precision"] == pytest.approx(0.8)
  assert result.scalars["after_train_recall"] == pytest.approx(8.0 / 9.0)
  assert result.scalars["after_train_accuracy"] == pytest.approx(13.0 / 16.0)


def test_classification_metrics_rates():
  raw = MetricsBundle(
    scalars={
      "after_train_tp": 8.0, "after_train_fp": 2.0,
      "after_train_tn": 5.0, "after_train_fn": 1.0,
      "after_train_n": 16.0,
    },
    histograms={},
  )
  result = classification_metrics(raw)
  assert result.scalars["after_train_fpr"] == pytest.approx(2.0 / 7.0)
  assert result.scalars["after_train_fnr"] == pytest.approx(1.0 / 9.0)
  assert result.scalars["after_train_tnr"] == pytest.approx(5.0 / 7.0)
  assert result.scalars["after_train_recall"] + result.scalars["after_train_fnr"] == pytest.approx(1.0)
  assert result.scalars["after_train_fpr"] + result.scalars["after_train_tnr"] == pytest.approx(1.0)
  assert "after_train_tpr" not in result.scalars


def test_classification_metrics_no_positives():
  raw = MetricsBundle(
    scalars={
      "after_train_tp": 0.0, "after_train_fp": 0.0,
      "after_train_tn": 10.0, "after_train_fn": 0.0,
      "after_train_n": 10.0,
    },
    histograms={},
  )
  result = classification_metrics(raw)
  assert result.scalars["after_train_precision"] == 0.0
  assert result.scalars["after_train_recall"] == 0.0
  assert result.scalars["after_train_f1"] == 0.0
  assert result.scalars["after_train_fnr"] == 0.0
  assert result.scalars["after_train_fpr"] == 0.0
  assert result.scalars["after_train_tnr"] == pytest.approx(1.0)


def test_classification_metrics_skips_missing_stages():
  raw = MetricsBundle(scalars={"some_key": 1.0}, histograms={})
  result = classification_metrics(raw)
  assert "before_train_precision" not in result.scalars


def test_classification_metrics_retains_histograms():
  m = BinaryMetrics(auc_bins=20)
  m.update(torch.tensor([5.0, -5.0, 3.0, -3.0]), torch.tensor([1.0, 0.0, 1.0, 0.0]), EvalContext(4))
  bundle = _strip_sum(m.collect())
  result = bundle + classification_metrics(bundle)
  assert "after_train_roc_pos" in result.histograms
  assert "after_train_roc_neg" in result.histograms
  assert "after_train_roc_auc" in result.scalars


def test_classification_metrics_returns_only_derived():
  raw = MetricsBundle(
    scalars={"after_train_n": 4.0, "after_train_tp": 2.0, "after_train_fp": 1.0,
             "after_train_tn": 1.0, "after_train_fn": 0.0},
    histograms={"after_train_roc_pos": [0.9], "after_train_roc_neg": [0.1]},
  )
  derived = classification_metrics(raw)
  assert "after_train_n" not in derived.scalars
  assert "after_train_tp" not in derived.scalars
  assert derived.histograms == {}
  assert "after_train_precision" in derived.scalars


def test_metricsbundle_add_merges_scalars_and_histograms():
  a = MetricsBundle({"x": 1.0}, {"h": [1.0]})
  b = MetricsBundle({"y": 2.0}, {"g": [2.0]})
  c = a + b
  assert isinstance(c, MetricsBundle)
  assert c.scalars == {"x": 1.0, "y": 2.0}
  assert c.histograms == {"h": [1.0], "g": [2.0]}
  assert (a + MetricsBundle({"x": 9.0}, {})).scalars["x"] == 9.0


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
  result = _derive_via([6.0, 4.0, 3.0, -3.0, -4.0, -6.0],
                       [1.0, 1.0, 1.0, 0.0, 0.0, 0.0])
  assert result.scalars["after_train_pr_auc"] == pytest.approx(1.0)


def test_derive_pr_auc_single_class():
  result = _derive_via([1.0, 2.0, 3.0], [1.0, 1.0, 1.0])
  assert result.scalars["after_train_pr_auc"] == 0.0


def test_derive_pr_auc_matches_average_precision():
  torch.manual_seed(9)
  logits = (torch.randn(400) * 1.5).tolist()
  targets = [1.0 if torch.sigmoid(torch.tensor(x * 0.9)).item() > torch.rand(1).item() else 0.0
             for x in logits]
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
  result = _derive_via(logits, targets, bins=500)
  assert result.scalars["after_train_pr_auc"] == pytest.approx(ap, abs=2e-3)


def test_aggregate_auc_across_agents():
  a = BinaryMetrics(auc_bins=100)
  a.update(torch.tensor([5.0, -1.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  b = BinaryMetrics(auc_bins=100)
  b.update(torch.tensor([1.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result, weights = aggregate_metrics([a.collect(), b.collect()])
  result += classification_metrics(result)
  assert result.scalars["after_train_roc_auc"] == pytest.approx(1.0)
  assert result.scalars["after_train_pr_auc"] == pytest.approx(1.0)
  assert "after_train_roc_pos" in result.histograms
  assert "after_train_roc_neg" in result.histograms
  assert weights == [2.0, 2.0]


def test_aggregate_auc_histogram_elementwise_sum():
  a = BinaryMetrics(auc_bins=4)
  a.update(torch.tensor([5.0]), torch.tensor([1.0]), EvalContext(4))
  b = BinaryMetrics(auc_bins=4)
  b.update(torch.tensor([5.0]), torch.tensor([0.0]), EvalContext(4))
  bundle_a = a.collect()
  bundle_b = b.collect()
  result, _ = aggregate_metrics([bundle_a, bundle_b])
  expected = [
    bundle_a.histograms["after_train_roc_pos"][i] + bundle_b.histograms["after_train_roc_pos"][i]
    for i in range(4)
  ]
  assert result.histograms["after_train_roc_pos"] == expected


def test_plain_binary_metrics_has_no_roc_auc():
  m = BinaryMetrics()
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result, _ = aggregate_metrics([m.collect()])
  result = classification_metrics(result)
  assert "after_train_roc_auc" not in result.scalars
  assert "after_train_pr_auc" not in result.scalars
  assert "after_train_accuracy" in result.scalars


def test_derive_threshold_at_tpr_perfect_separation():
  m = BinaryMetrics(auc_bins=100)
  m.update(torch.tensor([6.0, 4.0, 3.0, -3.0, -4.0, -6.0]),
           torch.tensor([1.0, 1.0, 1.0, 0.0, 0.0, 0.0]), EvalContext(4))
  result = classification_metrics(_strip_sum(m.collect()), target_tpr=0.95)
  assert result.scalars["after_train_tuned_tpr"] == pytest.approx(1.0)
  assert result.scalars["after_train_tuned_fpr"] == pytest.approx(0.0)
  assert result.scalars["after_train_tuned_threshold"] == pytest.approx(math.log(0.95 / 0.05), abs=1e-6)


def test_derive_threshold_at_tpr_recall_fpr_tradeoff():
  logits = [2.0, 2.0, -1.0, 1.0, -2.0, -2.0]
  targets = [1.0, 1.0, 1.0, 0.0, 0.0, 0.0]
  m = BinaryMetrics(auc_bins=100)
  m.update(torch.tensor(logits), torch.tensor(targets), EvalContext(4))
  raw = _strip_sum(m.collect())
  strict = classification_metrics(raw, target_tpr=0.95)
  loose = classification_metrics(raw, target_tpr=0.6)
  assert strict.scalars["after_train_tuned_tpr"] >= 0.95
  assert loose.scalars["after_train_tuned_tpr"] >= 0.6
  assert strict.scalars["after_train_tuned_threshold"] < loose.scalars["after_train_tuned_threshold"]
  assert strict.scalars["after_train_tuned_fpr"] >= loose.scalars["after_train_tuned_fpr"]


def test_derive_no_tuning_without_target():
  m = BinaryMetrics(auc_bins=50)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result = classification_metrics(_strip_sum(m.collect()))
  assert not any(k.endswith("_tuned_threshold") or k.endswith("_tuned_tpr") for k in result.scalars)


def test_derive_no_tuning_without_histogram():
  raw = MetricsBundle(
    scalars={
      "after_train_tp": 8.0, "after_train_fp": 2.0,
      "after_train_tn": 5.0, "after_train_fn": 1.0, "after_train_n": 16.0,
    },
    histograms={},
  )
  result = classification_metrics(raw, target_tpr=0.95)
  assert "after_train_tuned_threshold" not in result.scalars


def test_derive_tuning_retains_histogram_via_aggregate():
  a = BinaryMetrics(auc_bins=100)
  a.update(torch.tensor([5.0, -1.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  b = BinaryMetrics(auc_bins=100)
  b.update(torch.tensor([1.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  result, _ = aggregate_metrics([a.collect(), b.collect()])
  result += classification_metrics(result, target_tpr=0.95)
  assert result.scalars["after_train_tuned_tpr"] >= 0.95
  assert "after_train_roc_pos" in result.histograms
  assert "after_train_roc_neg" in result.histograms


def test_aggregate_sum():
  m1 = MetricsBundle(scalars={"after_train_tp_sum": 5.0}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_tp_sum": 3.0}, histograms={})
  result, _ = aggregate_metrics([m1, m2])
  assert result.scalars["after_train_tp"] == 8.0


def test_aggregate_avg():
  m1 = MetricsBundle(scalars={"after_train_auc_avg": 0.8}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_auc_avg": 0.9}, histograms={})
  result, _ = aggregate_metrics([m1, m2])
  assert result.scalars["after_train_auc"] == pytest.approx(0.85)


def test_aggregate_min():
  m1 = MetricsBundle(scalars={"after_train_loss_min": 0.3}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_loss_min": 0.1}, histograms={})
  result, _ = aggregate_metrics([m1, m2])
  assert result.scalars["after_train_loss"] == pytest.approx(0.1)


def test_aggregate_max():
  m1 = MetricsBundle(scalars={"after_train_grad_max": 2.0}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_grad_max": 5.0}, histograms={})
  result, _ = aggregate_metrics([m1, m2])
  assert result.scalars["after_train_grad"] == pytest.approx(5.0)


def test_aggregate_collision():
  m1 = MetricsBundle(scalars={"x_sum": 1.0, "x_avg": 2.0}, histograms={})
  with pytest.raises(ValueError, match="conflicting reductions"):
    aggregate_metrics([m1])


def test_aggregate_with_derive():
  m1 = MetricsBundle(
    scalars={
      "after_train_tp_sum": 10.0, "after_train_fp_sum": 2.0,
      "after_train_tn_sum": 5.0, "after_train_fn_sum": 3.0,
      "after_train_n_sum": 20.0,
    },
    histograms={},
  )
  m2 = MetricsBundle(
    scalars={
      "after_train_tp_sum": 5.0, "after_train_fp_sum": 1.0,
      "after_train_tn_sum": 3.0, "after_train_fn_sum": 1.0,
      "after_train_n_sum": 10.0,
    },
    histograms={},
  )
  result, weights = aggregate_metrics([m1, m2])
  result += classification_metrics(result)
  assert result.scalars["after_train_tp"] == 15.0
  assert result.scalars["after_train_precision"] == pytest.approx(15.0 / 18.0)
  assert weights == [20.0, 10.0]


def test_aggregate_empty():
  m1 = MetricsBundle(scalars={}, histograms={})
  m2 = MetricsBundle(scalars={}, histograms={})
  result, weights = aggregate_metrics([m1, m2])
  assert result.scalars == {}
  assert result.histograms == {}
  assert weights == [1.0, 1.0]


def test_aggregate_weights_from_latest_stage():
  m1 = MetricsBundle(scalars={"before_train_n_sum": 10.0, "after_train_n_sum": 20.0}, histograms={})
  m2 = MetricsBundle(scalars={"before_train_n_sum": 10.0, "after_train_n_sum": 30.0}, histograms={})
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [20.0, 30.0]


def test_aggregate_weights_from_per_epoch_n():
  m1 = MetricsBundle(scalars={"after_epoch_0_n_sum": 8.0, "after_epoch_1_n_sum": 8.0}, histograms={})
  m2 = MetricsBundle(scalars={"after_epoch_0_n_sum": 12.0, "after_epoch_1_n_sum": 12.0}, histograms={})
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [8.0, 12.0]


def test_aggregate_strips_suffixes():
  m = MetricsBundle(scalars={"x_sum": 5.0, "y_avg": 0.5}, histograms={})
  result, _ = aggregate_metrics([m])
  assert "x" in result.scalars
  assert "y" in result.scalars
  assert "x_sum" not in result.scalars
  assert "y_avg" not in result.scalars


def test_aggregate_single_agent():
  m = MetricsBundle(
    scalars={"after_train_tp_sum": 7.0, "after_train_n_sum": 10.0},
    histograms={"after_train_roc_pos": [1.0, 2.0, 3.0]},
  )
  result, weights = aggregate_metrics([m])
  assert result.scalars["after_train_tp"] == 7.0
  assert result.histograms["after_train_roc_pos"] == [1.0, 2.0, 3.0]
  assert weights == [10.0]


def test_aggregate_histogram_union_missing_key():
  # agent A has roc_pos; agent B does not — key still appears in result
  m1 = MetricsBundle(
    scalars={"after_train_n_sum": 5.0},
    histograms={"after_train_roc_pos": [1.0, 0.0, 2.0]},
  )
  m2 = MetricsBundle(scalars={"after_train_n_sum": 3.0}, histograms={})
  result, _ = aggregate_metrics([m1, m2])
  assert result.histograms["after_train_roc_pos"] == [1.0, 0.0, 2.0]


def test_aggregate_histogram_length_mismatch_raises():
  m1 = MetricsBundle(scalars={}, histograms={"after_train_roc_pos": [1.0, 2.0]})
  m2 = MetricsBundle(scalars={}, histograms={"after_train_roc_pos": [1.0, 2.0, 3.0]})
  with pytest.raises(ValueError, match="mismatched lengths"):
    aggregate_metrics([m1, m2])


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


def test_multiclass_update():
  m = MulticlassMetrics(num_classes=3)
  logits = torch.tensor([[10.0, 0.0, 0.0], [0.0, 10.0, 0.0], [0.0, 0.0, 10.0], [10.0, 0.0, 0.0]])
  targets = torch.tensor([0, 1, 2, 1])
  m.update(logits, targets, EvalContext(4))
  result = m.collect()
  assert result.scalars["after_train_n_sum"] == 4.0
  assert result.scalars["after_train_correct_sum"] == 3.0
  assert result.scalars["after_train_tp_0_sum"] == 1.0
  assert result.scalars["after_train_fp_0_sum"] == 1.0
  assert result.scalars["after_train_fn_1_sum"] == 1.0


def test_multiclass_multiple_batches():
  m = MulticlassMetrics(num_classes=2)
  m.update(torch.tensor([[10.0, 0.0], [0.0, 10.0]]), torch.tensor([0, 1]), EvalContext(1))
  m.update(torch.tensor([[0.0, 10.0], [10.0, 0.0]]), torch.tensor([0, 0]), EvalContext(1))
  result = m.collect()
  assert result.scalars["before_train_n_sum"] == 4.0
  assert result.scalars["before_train_correct_sum"] == 3.0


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
    def dump(self) -> MetricsBundle:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x)

  m = torch.jit.script(Model())
  out = m(torch.randn(6, 4))
  m.evaluate(out, torch.tensor([0, 1, 2, 0, 1, 2]), 4)
  result = m.dump()
  assert result.scalars["after_train_n_sum"] == 6.0


def test_multiclass_with_custom_tracking():
  m = MulticlassMetrics(num_classes=2)
  m.update(torch.tensor([[10.0, 0.0], [0.0, 10.0]]), torch.tensor([0, 1]), EvalContext(4))
  m.track_avg("top2_acc", 1.0, EvalContext(4))
  result = m.collect()
  assert "after_train_tp_0_sum" in result.scalars
  assert result.scalars["after_train_top2_acc_avg"] == pytest.approx(1.0)


def test_multiclass_metrics():
  raw = MetricsBundle(
    scalars={
      "after_train_n": 10.0, "after_train_correct": 8.0,
      "after_train_tp_0": 4.0, "after_train_fp_0": 1.0, "after_train_fn_0": 0.0,
      "after_train_tp_1": 4.0, "after_train_fp_1": 1.0, "after_train_fn_1": 0.0,
    },
    histograms={},
  )
  result = multiclass_metrics(raw, 2)
  assert result.scalars["after_train_accuracy"] == pytest.approx(0.8)
  assert result.scalars["after_train_precision_0"] == pytest.approx(0.8)
  assert result.scalars["after_train_precision_1"] == pytest.approx(0.8)
  assert result.scalars["after_train_macro_precision"] == pytest.approx(0.8)
  assert result.scalars["after_train_macro_recall"] == pytest.approx(1.0)


def test_multiclass_metrics_empty_class():
  raw = MetricsBundle(
    scalars={
      "after_train_n": 5.0, "after_train_correct": 5.0,
      "after_train_tp_0": 5.0, "after_train_fp_0": 0.0, "after_train_fn_0": 0.0,
      "after_train_tp_1": 0.0, "after_train_fp_1": 0.0, "after_train_fn_1": 0.0,
    },
    histograms={},
  )
  result = multiclass_metrics(raw, 2)
  assert result.scalars["after_train_precision_1"] == 0.0
  assert result.scalars["after_train_macro_precision"] == pytest.approx(1.0)


def test_multiclass_metrics_skips_missing():
  raw = MetricsBundle(scalars={"some_key": 1.0}, histograms={})
  result = multiclass_metrics(raw, 3)
  assert "before_train_accuracy" not in result.scalars


def test_multiclass_metrics_retains_histograms():
  raw = MetricsBundle(
    scalars={"after_train_n": 4.0, "after_train_correct": 4.0,
             "after_train_tp_0": 4.0, "after_train_fp_0": 0.0, "after_train_fn_0": 0.0},
    histograms={"after_train_custom": [1.0, 2.0, 3.0]},
  )
  result = raw + multiclass_metrics(raw, 1)
  assert result.histograms["after_train_custom"] == [1.0, 2.0, 3.0]


def test_regression_update():
  m = RegressionMetrics()
  predictions = torch.tensor([1.0, 2.0, 3.0])
  targets = torch.tensor([1.5, 2.5, 2.5])
  m.update(predictions, targets, EvalContext(4))
  result = m.collect()
  assert result.scalars["after_train_n_sum"] == 3.0
  assert result.scalars["after_train_se_sum"] == pytest.approx(0.75)
  assert result.scalars["after_train_ae_sum"] == pytest.approx(1.5)


def test_regression_multiple_batches():
  m = RegressionMetrics()
  m.update(torch.tensor([1.0]), torch.tensor([2.0]), EvalContext(1))
  m.update(torch.tensor([3.0]), torch.tensor([3.0]), EvalContext(1))
  result = m.collect()
  assert result.scalars["before_train_n_sum"] == 2.0
  assert result.scalars["before_train_se_sum"] == pytest.approx(1.0)
  assert result.scalars["before_train_ae_sum"] == pytest.approx(1.0)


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
    def dump(self) -> MetricsBundle:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x).squeeze(1)

  m = torch.jit.script(Model())
  out = m(torch.randn(4, 2))
  m.evaluate(out, torch.randn(4), 4)
  result = m.dump()
  assert result.scalars["after_train_n_sum"] == 4.0


def test_regression_metrics():
  raw = MetricsBundle(
    scalars={
      "after_train_n": 4.0,
      "after_train_se": 2.0,
      "after_train_ae": 2.0,
      "after_train_target_sum": 10.0,
      "after_train_target_sq_sum": 30.0,
    },
    histograms={},
  )
  result = regression_metrics(raw)
  assert result.scalars["after_train_mse"] == pytest.approx(0.5)
  assert result.scalars["after_train_mae"] == pytest.approx(0.5)
  ss_tot = 30.0 - 100.0 / 4.0
  assert result.scalars["after_train_r2"] == pytest.approx(1.0 - 2.0 / ss_tot)


def test_regression_metrics_low_error():
  raw = MetricsBundle(
    scalars={
      "after_train_n": 4.0, "after_train_se": 0.04, "after_train_ae": 0.4,
      "after_train_target_sum": 10.0, "after_train_target_sq_sum": 30.0,
    },
    histograms={},
  )
  result = regression_metrics(raw)
  assert result.scalars["after_train_mse"] == pytest.approx(0.01)
  assert result.scalars["after_train_mae"] == pytest.approx(0.1)
  ss_tot = 30.0 - 100.0 / 4.0
  assert result.scalars["after_train_r2"] == pytest.approx(1.0 - 0.04 / ss_tot)


def test_regression_metrics_constant_target():
  raw = MetricsBundle(
    scalars={
      "after_train_n": 3.0, "after_train_se": 1.5, "after_train_ae": 1.5,
      "after_train_target_sum": 6.0, "after_train_target_sq_sum": 12.0,
    },
    histograms={},
  )
  result = regression_metrics(raw)
  assert result.scalars["after_train_mse"] == pytest.approx(0.5)
  assert result.scalars["after_train_r2"] == pytest.approx(0.0)


def test_regression_metrics_skips_missing():
  raw = MetricsBundle(scalars={"some_key": 1.0}, histograms={})
  result = regression_metrics(raw)
  assert "before_train_mse" not in result.scalars


def test_regression_metrics_retains_histograms():
  raw = MetricsBundle(
    scalars={
      "after_train_n": 4.0, "after_train_se": 2.0, "after_train_ae": 2.0,
      "after_train_target_sum": 10.0, "after_train_target_sq_sum": 30.0,
    },
    histograms={"after_train_custom": [0.5, 1.5]},
  )
  result = raw + regression_metrics(raw)
  assert result.histograms["after_train_custom"] == [0.5, 1.5]


# --- histogram_edges: track_histogram + collect ---

def test_track_histogram_with_edges_stored_in_bundle():
  m = Metrics()
  ctx = EvalContext(4)
  m.track_histogram("feat", [1.0, 2.0, 3.0], ctx, edges=[0.0, 1.0, 2.0, 3.0])
  bundle = m.collect()
  assert bundle.histogram_edges is not None
  assert bundle.histogram_edges["after_train_feat"] == [0.0, 1.0, 2.0, 3.0]


def test_track_histogram_without_edges_absent_from_bundle():
  m = Metrics()
  ctx = EvalContext(4)
  m.track_histogram("feat", [1.0, 2.0, 3.0], ctx)
  bundle = m.collect()
  edges = bundle.histogram_edges or {}
  assert "after_train_feat" not in edges


def test_track_histogram_edges_stored_once_on_repeated_calls():
  # edges are identical per key; setdefault means second call does not overwrite
  m = Metrics()
  ctx = EvalContext(4)
  m.track_histogram("h", [1.0], ctx, edges=[0.0, 1.0])
  m.track_histogram("h", [2.0], ctx, edges=[0.0, 1.0])
  bundle = m.collect()
  assert bundle.histogram_edges["after_train_h"] == [0.0, 1.0]


def test_track_histogram_edges_not_summed():
  # counts accumulate; edges stay as the original list
  m = Metrics()
  ctx = EvalContext(4)
  m.track_histogram("h", [1.0, 2.0], ctx, edges=[0.0, 0.5, 1.0])
  m.track_histogram("h", [3.0, 4.0], ctx, edges=[0.0, 0.5, 1.0])
  bundle = m.collect()
  assert bundle.histograms["after_train_h"] == [4.0, 6.0]
  assert bundle.histogram_edges["after_train_h"] == [0.0, 0.5, 1.0]


def test_track_histogram_stage_key_prefix_applied_to_edges():
  m = Metrics()
  m.track_histogram("v", [1.0], EvalContext(1), edges=[0.0, 1.0])
  bundle = m.collect()
  assert "before_train_v" in (bundle.histogram_edges or {})


# --- MetricsBundle.__add__ merges histogram_edges ---

def test_metricsbundle_add_merges_histogram_edges():
  a = MetricsBundle({"x": 1.0}, {"h": [1.0]}, {"h": [0.0, 1.0]})
  b = MetricsBundle({"y": 2.0}, {"g": [2.0]}, {"g": [0.0, 0.5, 1.0]})
  c = a + b
  assert c.histogram_edges["h"] == [0.0, 1.0]
  assert c.histogram_edges["g"] == [0.0, 0.5, 1.0]


def test_metricsbundle_add_later_wins_on_edges_key_clash():
  a = MetricsBundle({}, {"h": [1.0]}, {"h": [0.0, 1.0]})
  b = MetricsBundle({}, {"h": [2.0]}, {"h": [10.0, 20.0]})
  c = a + b
  assert c.histogram_edges["h"] == [10.0, 20.0]


def test_metricsbundle_add_with_none_edges_is_safe():
  # 2-arg bundle has histogram_edges=None; must not crash
  a = MetricsBundle({"x": 1.0}, {"h": [1.0]}, {"h": [0.0, 1.0]})
  b = MetricsBundle({"y": 2.0}, {"g": [2.0]})
  c = a + b
  assert c.histogram_edges["h"] == [0.0, 1.0]
  assert "g" not in c.histogram_edges


def test_metricsbundle_two_arg_construction_backward_compat():
  # regression guard: 2-arg construction must still work (histogram_edges defaults to None)
  bundle = MetricsBundle(scalars={"a": 1.0}, histograms={"h": [1.0, 2.0]})
  assert bundle.scalars["a"] == 1.0
  assert bundle.histograms["h"] == [1.0, 2.0]
  assert bundle.histogram_edges is None


# --- aggregate_metrics carries edges (take-any, not summed) ---

def test_aggregate_metrics_carries_edges_both_agents_have_them():
  edges = [0.0, 0.25, 0.5, 0.75, 1.0]
  m1 = MetricsBundle(
    scalars={"after_train_n_sum": 4.0},
    histograms={"after_train_h": [1.0, 0.0, 2.0, 1.0]},
    histogram_edges={"after_train_h": edges},
  )
  m2 = MetricsBundle(
    scalars={"after_train_n_sum": 4.0},
    histograms={"after_train_h": [0.0, 2.0, 1.0, 1.0]},
    histogram_edges={"after_train_h": edges},
  )
  result, _ = aggregate_metrics([m1, m2])
  assert result.histogram_edges["after_train_h"] == edges


def test_aggregate_metrics_edges_not_summed_across_agents():
  edges = [0.0, 0.5, 1.0]
  m1 = MetricsBundle({}, {"after_train_h": [1.0, 3.0]}, {"after_train_h": edges})
  m2 = MetricsBundle({}, {"after_train_h": [2.0, 4.0]}, {"after_train_h": edges})
  result, _ = aggregate_metrics([m1, m2])
  # counts are summed; edges must equal the original, not doubled
  assert result.histograms["after_train_h"] == [3.0, 7.0]
  assert result.histogram_edges["after_train_h"] == edges


def test_aggregate_metrics_carries_edges_from_single_agent():
  edges = [0.0, 0.5, 1.0]
  m1 = MetricsBundle({}, {"after_train_h": [1.0, 2.0]}, {"after_train_h": edges})
  m2 = MetricsBundle({}, {"after_train_h": [3.0, 4.0]})
  result, _ = aggregate_metrics([m1, m2])
  assert result.histogram_edges["after_train_h"] == edges


def test_aggregate_metrics_counts_no_edges_gives_empty_edges():
  m1 = MetricsBundle({}, {"after_train_h": [1.0, 2.0]})
  m2 = MetricsBundle({}, {"after_train_h": [3.0, 4.0]})
  result, _ = aggregate_metrics([m1, m2])
  edges = result.histogram_edges or {}
  assert "after_train_h" not in edges


def test_aggregate_metrics_skips_invalid_edges_adopts_valid_ones():
  good = [0.0, 0.5, 1.0]
  m1 = MetricsBundle({}, {"after_train_h": [1.0, 2.0]}, {"after_train_h": [1.0, 1.0, 0.0]})
  m2 = MetricsBundle({}, {"after_train_h": [3.0, 4.0]}, {"after_train_h": good})
  result, _ = aggregate_metrics([m1, m2])
  assert result.histogram_edges["after_train_h"] == good
  assert result.histograms["after_train_h"] == [4.0, 6.0]


def test_aggregate_metrics_skips_wrong_length_edges_adopts_valid_ones():
  good = [0.0, 0.5, 1.0]
  m1 = MetricsBundle({}, {"after_train_h": [1.0, 2.0]}, {"after_train_h": [0.0, 1.0]})
  m2 = MetricsBundle({}, {"after_train_h": [3.0, 4.0]}, {"after_train_h": good})
  result, _ = aggregate_metrics([m1, m2])
  assert result.histogram_edges["after_train_h"] == good
  assert result.histograms["after_train_h"] == [4.0, 6.0]


def test_aggregate_metrics_only_bad_edges_falls_back_to_index_axis():
  m1 = MetricsBundle({"acc_avg": 0.9}, {"after_train_h": [1.0, 2.0]}, {"after_train_h": [1.0, 1.0, 0.0]})
  m2 = MetricsBundle({"acc_avg": 0.7}, {"after_train_h": [3.0, 4.0]})
  result, _ = aggregate_metrics([m1, m2])
  edges = result.histogram_edges or {}
  assert "after_train_h" not in edges
  assert result.histograms["after_train_h"] == [4.0, 6.0]
  assert result.scalars["acc"] == pytest.approx(0.8)


# --- BinaryMetrics emits real edges ---

def test_binary_metrics_auc_bins_emits_roc_edges_correct_length():
  bins = 4
  m = BinaryMetrics(auc_bins=bins)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  bundle = m.collect()
  edges = (bundle.histogram_edges or {}).get("after_train_roc_pos")
  assert edges is not None
  assert len(edges) == bins + 1


def test_binary_metrics_auc_bins_edges_span_zero_to_one():
  bins = 4
  m = BinaryMetrics(auc_bins=bins)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  bundle = m.collect()
  edges = (bundle.histogram_edges or {})["after_train_roc_pos"]
  assert edges[0] == pytest.approx(0.0)
  assert edges[-1] == pytest.approx(1.0)


def test_binary_metrics_auc_bins_edges_values():
  bins = 4
  m = BinaryMetrics(auc_bins=bins)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  bundle = m.collect()
  expected = [float(j) / float(bins) for j in range(bins + 1)]
  assert (bundle.histogram_edges or {})["after_train_roc_pos"] == pytest.approx(expected)
  assert (bundle.histogram_edges or {})["after_train_roc_neg"] == pytest.approx(expected)


def test_binary_metrics_roc_pos_and_neg_share_same_edges():
  bins = 4
  m = BinaryMetrics(auc_bins=bins)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  bundle = m.collect()
  assert (bundle.histogram_edges or {})["after_train_roc_pos"] == (bundle.histogram_edges or {})["after_train_roc_neg"]


def test_binary_metrics_auc_bins_zero_no_edges():
  m = BinaryMetrics(auc_bins=0)
  m.update(torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  bundle = m.collect()
  edges = bundle.histogram_edges or {}
  assert "after_train_roc_pos" not in edges
  assert "after_train_roc_neg" not in edges
