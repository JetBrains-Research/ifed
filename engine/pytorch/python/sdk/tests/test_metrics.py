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
  weighted_fedavg, _prefixes_with,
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
  for name, edges in BinaryMetrics(auc_bins=16).metric_schema().items():
    if isinstance(edges, tuple):
      assert result.histogram_edges[f"after_train_{name}"] == list(edges)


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


@pytest.mark.parametrize("scalars", [
  {"n": 10.0, "loss": 0.5},
  {"n_sum": 10.0, "loss": 0.5},
  {"loss": 9.0, "loss_avg": 0.5},
  {"before_train_loss": 0.5},
  {"after_train_loss": 0.5},
  {"after_epoch_loss": 0.5},
  {"after_epoch_0_loss": 0.5},
  {"loss_median": 0.5},
])
@pytest.mark.parametrize("count", [1, 2])
def test_aggregate_rejects_scalar_inputs_without_reduction_suffixes(scalars, count):
  with pytest.raises(ValueError, match="without a reduction suffix") as error:
    aggregate_metrics([MetricsBundle(scalars, {}) for _ in range(count)])
  message = str(error.value)
  assert "no agent metrics it can pool" in message
  assert next(key for key in scalars if not key.endswith(("_sum", "_avg"))) in message
  for suffix in ("_sum", "_avg", "_min", "_max"):
    assert suffix in message
  assert "collect()" in message


@pytest.mark.parametrize("bad_index", [0, 1])
@pytest.mark.parametrize("shared_keys", [False, True])
def test_aggregate_skips_the_entire_bundle_with_an_unsuffixed_scalar(bad_index, shared_keys):
  good = MetricsBundle({"n_sum": 2.0, "loss_avg": 0.5}, {}, avg_weights={"loss_avg": 2.0})
  bad = MetricsBundle({"n_sum": 100.0, "loss": 9.0}, {})
  if shared_keys:
    bad = bad._replace(scalars={**bad.scalars, "loss_avg": 9.0}, avg_weights={"loss_avg": 100.0})
  bundles = [good]
  bundles.insert(bad_index, bad)
  with pytest.warns(RuntimeWarning, match=rf"{bad_index}: .*'loss' without a reduction suffix") as reported:
    result, weights = aggregate_metrics(bundles)
  assert len(reported) == 1
  assert result.scalars == {"n": 2.0, "loss": 0.5}
  expected_weights = [2.0]
  expected_weights.insert(bad_index, 0.0)
  assert weights == expected_weights


def test_aggregate_bounds_the_unsuffixed_scalar_name_in_diagnostics():
  key = "x" * 10000
  with pytest.raises(ValueError, match="without a reduction suffix") as error:
    aggregate_metrics([MetricsBundle({key: 1.0}, {})])
  message = str(error.value)
  assert "'" + "x" * 64 + "'" in message
  assert "x" * 65 not in message


def test_aggregate_accepts_histogram_names_without_scalar_reduction_suffixes():
  result, weights = aggregate_metrics([
    MetricsBundle({}, {"loss": [1.0, 2.0]}),
    MetricsBundle({}, {"loss": [3.0, 4.0]}),
  ])
  assert result.scalars == {}
  assert result.histograms == {"loss": [4.0, 6.0]}
  assert weights == [1.0, 1.0]


def test_aggregate_accepts_a_metric_whose_name_ends_in_reduction_text():
  result, _ = aggregate_metrics([
    MetricsBundle({"target_sum_sum": 2.0}, {}),
    MetricsBundle({"target_sum_sum": 3.0}, {}),
  ])
  assert result.scalars == {"target_sum": 5.0}
  assert result.overall("target_sum") == 5.0


@pytest.mark.filterwarnings("error::RuntimeWarning")
@pytest.mark.parametrize("name", ["before_train", "after_train", "after_epoch"])
@pytest.mark.parametrize("how,expected", [("sum", 8.0), ("avg", 4.0), ("min", 2.0), ("max", 6.0)])
@pytest.mark.parametrize("stage,epoch,prefix", [
  (0, -1, ""),
  (1, -1, "before_train_"),
  (2, -1, "after_epoch_"),
  (2, 0, "after_epoch_0_"),
  (4, -1, "after_train_"),
])
@pytest.mark.parametrize("scripted", [False, True])
def test_aggregate_accepts_bare_stage_words_as_metric_names(name, how, expected, stage, epoch, prefix, scripted):
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = Metrics()

    def forward(self, name: str, how: str, value: float, ctx: EvalContext) -> MetricsBundle:
      if how == "sum":
        self.metrics.track_sum(name, value, ctx)
      elif how == "avg":
        self.metrics.track_avg(name, value, ctx)
      elif how == "min":
        self.metrics.track_min(name, value, ctx)
      else:
        self.metrics.track_max(name, value, ctx)
      return self.metrics.collect()

  bundles = []
  for value in (2.0, 6.0):
    model = torch.jit.script(Model()) if scripted else Model()
    # TorchScript returns a generated tuple type; reconstruct the Python wire type.
    bundle = MetricsBundle(*model(name, how, value, EvalContext(stage, epoch)))
    assert bundle.scalars == {prefix + name + "_" + how: value}
    bundles.append(bundle)
  result, weights = aggregate_metrics(bundles)
  assert result.scalars == {prefix + name: expected}
  assert weights == [1.0, 1.0]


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


# --- the round's own 'n' is the weight, not an evaluation stage's ---

def test_round_n_outweighs_an_after_train_n():
  # an eval stage counts the rows it scored; agent 2 scored none of its 30
  m1 = MetricsBundle(scalars={"n_sum": 10.0, "after_train_n_sum": 10.0}, histograms={})
  m2 = MetricsBundle(scalars={"n_sum": 30.0, "after_train_n_sum": 0.0}, histograms={})
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [10.0, 30.0]


def test_round_n_outweighs_a_per_epoch_n():
  m1 = MetricsBundle(scalars={"n_sum": 10.0, "after_epoch_0_n_sum": 2.0}, histograms={})
  m2 = MetricsBundle(scalars={"n_sum": 30.0, "after_epoch_0_n_sum": 2.0}, histograms={})
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [10.0, 30.0]


def test_round_n_outweighs_a_before_train_n():
  m1 = MetricsBundle(scalars={"n_sum": 10.0, "before_train_n_sum": 4.0}, histograms={})
  m2 = MetricsBundle(scalars={"n_sum": 30.0, "before_train_n_sum": 4.0}, histograms={})
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [10.0, 30.0]


def test_round_n_outweighs_an_empty_eval_slice_of_binary_metrics():
  """The default build_train path: the dump reports the round's rows, BinaryMetrics its own."""
  def agent(rows: int, scored: int) -> MetricsBundle:
    m = BinaryMetrics()
    m.update(torch.ones(scored), torch.ones(scored), EvalContext(4))
    # _add_sum is what the generated dump uses: 'n' is reserved by BinaryMetrics.update()
    m._add_sum("n", float(rows), EvalContext(0))
    return m.collect()

  _, weights = aggregate_metrics([agent(10, 10), agent(30, 0)])
  assert weights == [10.0, 30.0]


def test_stage_n_still_weights_a_round_that_reports_no_round_n():
  m1 = MetricsBundle(scalars={"after_train_n_sum": 10.0}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_n_sum": 30.0}, histograms={})
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [10.0, 30.0]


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


def test_aggregate_histogram_ragged_key_set_keeps_shared_scalars():
  m1 = MetricsBundle(
    scalars={"after_train_n_sum": 5.0},
    histograms={"after_train_roc_pos": [1.0, 0.0, 2.0]},
  )
  m2 = MetricsBundle(scalars={"after_train_n_sum": 3.0}, histograms={})
  with pytest.warns(RuntimeWarning, match="omitted.*after_train_roc_pos"):
    result, weights = aggregate_metrics([m1, m2])
  assert result.scalars == {"after_train_n": 8.0}
  assert result.histograms == {}
  assert weights == [5.0, 3.0]


def test_aggregate_histogram_length_mismatch_raises():
  m1 = MetricsBundle(scalars={}, histograms={"after_train_roc_pos": [1.0, 2.0]})
  m2 = MetricsBundle(scalars={}, histograms={"after_train_roc_pos": [1.0, 2.0, 3.0]})
  with pytest.raises(ValueError, match="no compatible metric keys"):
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


# --- illegitimate weights raise instead of silently returning a wrong model ---

def test_weighted_fedavg_rejects_all_zero_weights():
  # every agent reported n zero: normalization is skipped and every parameter averages to zero
  p1 = {"w": torch.tensor([1.0, 2.0])}
  p2 = {"w": torch.tensor([3.0, 4.0])}
  with pytest.raises(ValueError, match="sum to zero"):
    weighted_fedavg([p1, p2], [0.0, 0.0])


def test_weighted_fedavg_skips_the_weight_that_would_cancel_the_total():
  # unskipped these cancel the divisor, and the skipped normalization returns 1.0 as 200000.0
  p1 = {"w": torch.tensor([1.0])}
  p2 = {"w": torch.tensor([-1.0])}
  with pytest.warns(RuntimeWarning, match="negative"):
    out = weighted_fedavg([p1, p2], [100000.0, -100000.0])
  assert float(out["w"]) == pytest.approx(1.0)


def test_weighted_fedavg_skips_the_agent_whose_weight_is_negative():
  # kept in, w = [1.5, -0.5] would extrapolate to -5.0, outside every agent's own value
  p1 = {"w": torch.tensor([0.0])}
  p2 = {"w": torch.tensor([10.0])}
  with pytest.warns(RuntimeWarning, match=r"1: .*negative weight \(-1\.0\)"):
    out = weighted_fedavg([p1, p2], [3.0, -1.0])
  assert float(out["w"]) == pytest.approx(0.0)


@pytest.mark.parametrize("broken", [float("nan"), float("inf")])
def test_weighted_fedavg_skips_the_agent_whose_weight_is_not_finite(broken):
  p1 = {"w": torch.tensor([1.0])}
  p2 = {"w": torch.tensor([5.0])}
  with pytest.warns(RuntimeWarning, match="not finite"):
    out = weighted_fedavg([p1, p2], [1.0, broken])
  assert float(out["w"]) == pytest.approx(1.0)


def test_weighted_fedavg_raises_when_every_weight_is_unusable():
  p1 = {"w": torch.tensor([1.0])}
  p2 = {"w": torch.tensor([5.0])}
  with pytest.raises(ValueError, match="no agent result it can average"):
    weighted_fedavg([p1, p2], [float("nan"), -1.0])


def test_weighted_fedavg_drops_a_weight_with_no_agent_behind_it():
  # kept in, the phantom weight lands in the divisor and scales the whole model down
  p1 = {"w": torch.tensor([1.0])}
  p2 = {"w": torch.tensor([1.0])}
  with pytest.warns(RuntimeWarning, match="3 weights for 2 agent results"):
    out = weighted_fedavg([p1, p2], [1.0, 1.0, 1.0])
  assert float(out["w"]) == pytest.approx(1.0)


def test_weighted_fedavg_skips_the_agent_whose_weight_is_not_a_number():
  # scalars.get("n") hands back None for the agent that reported none
  p1 = {"w": torch.tensor([1.0])}
  p2 = {"w": torch.tensor([9.0])}
  with pytest.warns(RuntimeWarning, match=r"1: .*not a number"):
    out = weighted_fedavg([p1, p2], [1.0, None])
  assert float(out["w"]) == pytest.approx(1.0)


def test_weighted_fedavg_skips_the_agent_that_has_no_weight_of_its_own():
  p1 = {"w": torch.tensor([1.0])}
  p2 = {"w": torch.tensor([3.0])}
  p3 = {"w": torch.tensor([99.0])}
  with pytest.warns(RuntimeWarning, match=r"2: .*no weight"):
    out = weighted_fedavg([p1, p2, p3], [1.0, 1.0])
  assert float(out["w"]) == pytest.approx(2.0)


def test_weighted_fedavg_raises_when_no_agent_of_the_round_has_a_weight():
  p1 = {"w": torch.tensor([1.0])}
  with pytest.raises(ValueError, match="no agent result it can average"):
    weighted_fedavg([p1], [])


def test_weighted_fedavg_rejects_no_agents():
  with pytest.raises(ValueError, match="no agents"):
    weighted_fedavg([], [])


def test_weighted_fedavg_rejects_the_zero_weights_aggregate_metrics_can_hand_it():
  """The documented aggregate() path: every agent scored no rows, so every weight is zero."""
  m1 = MetricsBundle(scalars={"after_train_n_sum": 0.0}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_n_sum": 0.0}, histograms={})
  _, weights = aggregate_metrics([m1, m2])

  assert weights == [0.0, 0.0]
  with pytest.raises(ValueError, match="sum to zero"):
    weighted_fedavg([{"w": torch.tensor([1.0])}, {"w": torch.tensor([2.0])}], weights)


# --- an agent result the average cannot use is skipped, not averaged in ---

def _w(value, key="w"):
  return {key: torch.tensor([float(value)])}


def test_weighted_fedavg_skips_an_agent_holding_a_nan():
  with pytest.warns(RuntimeWarning, match="not finite"):
    result = weighted_fedavg([_w(0.0), _w(10.0), _w(float("nan"))], [1.0, 1.0, 98.0])
  # the skipped agent's 98 left the divisor too, or the healthy pair would average to 0.1
  assert torch.allclose(result["w"], torch.tensor([5.0]))


def test_weighted_fedavg_skips_an_agent_holding_an_inf():
  with pytest.warns(RuntimeWarning, match="not finite"):
    result = weighted_fedavg([_w(4.0), _w(float("inf"))], [1.0, 3.0])
  assert torch.allclose(result["w"], torch.tensor([4.0]))


def test_weighted_fedavg_skips_the_whole_agent_when_one_of_its_keys_is_broken():
  healthy = {"a": torch.tensor([2.0]), "b": torch.tensor([6.0])}
  broken = {"a": torch.tensor([2.0]), "b": torch.tensor([float("nan")])}
  with pytest.warns(RuntimeWarning):
    result = weighted_fedavg([healthy, broken], [1.0, 1.0])
  # 'a' was finite on both, but a partly broken agent contributes nothing at all
  assert torch.allclose(result["a"], torch.tensor([2.0]))
  assert torch.allclose(result["b"], torch.tensor([6.0]))


def test_weighted_fedavg_skips_an_agent_that_sent_no_params():
  with pytest.warns(RuntimeWarning, match="no params"):
    result = weighted_fedavg([_w(4.0), None], [1.0, 3.0])
  assert torch.allclose(result["w"], torch.tensor([4.0]))


def test_weighted_fedavg_skips_an_agent_missing_a_key_the_majority_sent():
  full = {"a": torch.tensor([2.0]), "b": torch.tensor([4.0])}
  partial = {"a": torch.tensor([100.0])}
  with pytest.warns(RuntimeWarning, match="majority"):
    result = weighted_fedavg([dict(full), dict(full), partial], [1.0, 1.0, 98.0])
  assert torch.allclose(result["a"], torch.tensor([2.0]))
  assert torch.allclose(result["b"], torch.tensor([4.0]))


def test_weighted_fedavg_skips_an_agent_that_sent_an_extra_key():
  plain = {"a": torch.tensor([2.0])}
  extra = {"a": torch.tensor([100.0]), "spare": torch.tensor([1.0])}
  with pytest.warns(RuntimeWarning, match="majority"):
    result = weighted_fedavg([dict(plain), dict(plain), extra], [1.0, 1.0, 98.0])
  assert list(result) == ["a"]
  assert torch.allclose(result["a"], torch.tensor([2.0]))


def test_weighted_fedavg_skips_an_agent_whose_shape_disagrees_with_the_majority():
  right = {"w": torch.zeros(3)}
  wrong = {"w": torch.zeros(1)}
  with pytest.warns(RuntimeWarning, match="majority"):
    result = weighted_fedavg([dict(right), dict(right), wrong], [1.0, 1.0, 98.0])
  assert result["w"].shape == (3,)


def test_weighted_fedavg_skips_an_agent_whose_dtype_disagrees_with_the_majority():
  right = {"w": torch.zeros(2, dtype=torch.float32)}
  wrong = {"w": torch.zeros(2, dtype=torch.float64)}
  with pytest.warns(RuntimeWarning, match="majority"):
    result = weighted_fedavg([dict(right), dict(right), wrong], [1.0, 1.0, 98.0])
  assert result["w"].dtype == torch.float32


def test_weighted_fedavg_keeps_quiet_when_it_skips_nothing():
  import warnings as _warnings
  with _warnings.catch_warnings():
    _warnings.simplefilter("error")
    result = weighted_fedavg([_w(1.0), _w(3.0)], [1.0, 1.0])
  assert torch.allclose(result["w"], torch.tensor([2.0]))


def test_weighted_fedavg_names_every_agent_it_skipped_and_why():
  with pytest.warns(RuntimeWarning, match=r"skipped 2 of 4") as caught:
    weighted_fedavg([_w(1.0), None, _w(1.0), _w(float("nan"))], [1.0, 1.0, 1.0, 1.0])
  message = str(caught[0].message)
  assert "1" in message and "3" in message


def test_weighted_fedavg_rejects_a_round_whose_schemas_have_no_majority():
  # two agents, two different nets: there is no majority to believe over the other
  with pytest.raises(ValueError, match="different parameter names"):
    weighted_fedavg([_w(1.0, "a"), _w(1.0, "b")], [1.0, 1.0])


def test_weighted_fedavg_rejects_a_shape_split_with_no_majority():
  with pytest.raises(ValueError, match="different parameter shapes or dtypes"):
    weighted_fedavg([{"w": torch.zeros(3)}, {"w": torch.zeros(1)}], [1.0, 1.0])


def test_weighted_fedavg_rejects_a_round_where_every_agent_is_unusable():
  with pytest.raises(ValueError, match="no agent result it can average"):
    weighted_fedavg([_w(float("nan")), None], [1.0, 1.0])


def test_weighted_fedavg_rejects_a_round_whose_surviving_agents_all_weigh_zero():
  with pytest.warns(RuntimeWarning):
    with pytest.raises(ValueError, match="sum to zero"):
      weighted_fedavg([_w(1.0), _w(float("nan"))], [0.0, 30.0])


# --- an empty params dict is no schema, and the agreed schema decides the keys ---

def test_weighted_fedavg_rejects_a_round_where_every_agent_sent_an_empty_dict():
  with pytest.raises(ValueError, match="sent an empty params dict"):
    weighted_fedavg([{}, {}, {}], [1.0, 1.0, 1.0])


def test_weighted_fedavg_keeps_the_good_agent_when_the_other_sent_an_empty_dict():
  with pytest.warns(RuntimeWarning, match="empty params dict"):
    result = weighted_fedavg([_w(4.0), {}], [1.0, 3.0])
  assert torch.allclose(result["w"], torch.tensor([4.0]))


def test_weighted_fedavg_skips_the_one_agent_that_sent_an_empty_dict_among_two_good_ones():
  with pytest.warns(RuntimeWarning, match=r"\{2: 'sent an empty params dict"):
    result = weighted_fedavg([_w(0.0), _w(10.0), {}], [1.0, 1.0, 98.0])
  # the skipped agent's 98 left the divisor too, or the healthy pair would average to 0.1
  assert torch.allclose(result["w"], torch.tensor([5.0]))


def test_weighted_fedavg_tells_an_empty_dict_apart_from_no_params_at_all():
  with pytest.warns(RuntimeWarning) as caught:
    weighted_fedavg([_w(1.0), {}, None], [1.0, 1.0, 1.0])
  message = str(caught[0].message)
  assert "sent an empty params dict" in message
  assert "sent no params" in message


def test_weighted_fedavg_result_key_order_is_sorted_regardless_of_submission_order():
  reversed_order = {"z": torch.tensor([1.0]), "a": torch.tensor([3.0])}
  forward_order = {"a": torch.tensor([5.0]), "z": torch.tensor([7.0])}
  result = weighted_fedavg([reversed_order, forward_order], [1.0, 1.0])
  assert list(result) == ["a", "z"]
  assert torch.allclose(result["a"], torch.tensor([4.0]))
  assert torch.allclose(result["z"], torch.tensor([4.0]))


def test_weighted_fedavg_averages_the_full_key_set_when_the_first_agent_is_off_majority():
  off_majority = {"a": torch.tensor([100.0])}
  majority_one = {"b": torch.tensor([2.0]), "a": torch.tensor([2.0])}
  majority_two = {"a": torch.tensor([2.0]), "b": torch.tensor([6.0])}
  with pytest.warns(RuntimeWarning, match="majority"):
    result = weighted_fedavg([off_majority, majority_one, majority_two], [98.0, 1.0, 1.0])
  assert list(result) == ["a", "b"]
  assert torch.allclose(result["a"], torch.tensor([2.0]))
  assert torch.allclose(result["b"], torch.tensor([4.0]))


def test_weighted_fedavg_rejects_a_majority_empty_round_under_a_tight_skip_budget():
  with pytest.raises(ValueError, match="max_skipped_share=0.5"):
    weighted_fedavg([{}, {}, _w(5.0)], [1.0, 1.0, 1.0], max_skipped_share=0.5)


@pytest.mark.parametrize("share", [0.0, 0.24, 0.25, 1.0])
def test_weighted_fedavg_max_skipped_share_counts_agents_as_a_fraction(share):
  params = [_w(1.0), _w(2.0), _w(3.0), {}]
  if share < 0.25:
    with pytest.raises(ValueError, match=f"max_skipped_share={share}"):
      weighted_fedavg(params, [1.0] * 4, max_skipped_share=share)
  else:
    with pytest.warns(RuntimeWarning, match="skipped 1 of 4"):
      result = weighted_fedavg(params, [1.0] * 4, max_skipped_share=share)
    assert result["w"].item() == pytest.approx(2.0)


# --- no agent may outweigh its whole round, and the divisor must not overflow ---

def test_weighted_fedavg_skips_the_agent_whose_weight_dwarfs_the_round():
  with pytest.warns(RuntimeWarning, match="far over the round's median"):
    result = weighted_fedavg([_w(1.0), _w(2.0), _w(4.0)], [1e308, 1.0, 1.0])
  # the outlier's weight left the divisor too, or its own 1.0 would be the whole answer
  assert torch.allclose(result["w"], torch.tensor([3.0]))


def test_weighted_fedavg_skips_an_outlier_it_cannot_be_outvoted_on():
  with pytest.warns(RuntimeWarning, match="far over the round's median"):
    result = weighted_fedavg([_w(1.0), _w(2.0)], [1e12, 1.0])
  assert torch.allclose(result["w"], torch.tensor([2.0]))


def test_weighted_fedavg_skips_every_outlier_of_a_round_with_more_than_one():
  with pytest.warns(RuntimeWarning, match=r"2: .*far over.*3: .*far over"):
    result = weighted_fedavg([_w(1.0), _w(2.0), _w(9.0), _w(9.0)], [1.0, 1.0, 1e308, 1e308])
  assert torch.allclose(result["w"], torch.tensor([1.5]))


def test_weighted_fedavg_keeps_a_round_whose_row_counts_are_honestly_skewed():
  result = weighted_fedavg([_w(1.0), _w(3.0)], [10.0, 500_000.0])
  assert torch.allclose(result["w"], torch.tensor([3.0]), atol=1e-3)


def test_weighted_fedavg_rejects_a_round_whose_weights_overflow_when_summed():
  with pytest.raises(ValueError, match="overflow a float"):
    weighted_fedavg([_w(1.0), _w(2.0)], [1e308, 1e308])


def test_weighted_fedavg_outlier_check_ignores_the_weights_it_already_skipped():
  # the nan agent must not land in the median and drag the honest pair out with it
  with pytest.warns(RuntimeWarning, match="not finite"):
    result = weighted_fedavg([_w(1.0), _w(3.0), _w(5.0)], [1.0, 3.0, float("nan")])
  assert torch.allclose(result["w"], torch.tensor([2.5]))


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


def test_metricsbundle_add_rejects_histogram_key_clash():
  a = MetricsBundle({}, {"h": [1.0]}, {"h": [0.0, 1.0]})
  b = MetricsBundle({}, {"h": [2.0]}, {"h": [10.0, 20.0]})
  with pytest.raises(ValueError, match="would overwrite 'h'"):
    a + b


def test_metricsbundle_add_rejects_scalar_key_clash():
  with pytest.raises(ValueError, match="would overwrite 'x'"):
    MetricsBundle({"x": 1.0}, {}) + MetricsBundle({"x": 9.0}, {})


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


# --- aggregate_metrics keeps histogram boundaries consistent ---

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


def test_aggregate_metrics_rejects_an_ambiguous_mix_of_present_and_missing_edges():
  edges = [0.0, 0.5, 1.0]
  m1 = MetricsBundle({}, {"after_train_h": [1.0, 2.0]}, {"after_train_h": edges})
  m2 = MetricsBundle({}, {"after_train_h": [3.0, 4.0]})
  with pytest.raises(ValueError, match="no compatible metric keys"):
    aggregate_metrics([m1, m2])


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
  with pytest.warns(RuntimeWarning, match="histogram.*boundaries"):
    result, weights = aggregate_metrics([m1, m2])
  assert weights == [0.0, 1.0]
  assert result.histogram_edges["after_train_h"] == good
  assert result.histograms["after_train_h"] == [3.0, 4.0]


def test_aggregate_metrics_skips_wrong_length_edges_adopts_valid_ones():
  good = [0.0, 0.5, 1.0]
  m1 = MetricsBundle({}, {"after_train_h": [1.0, 2.0]}, {"after_train_h": [0.0, 1.0]})
  m2 = MetricsBundle({}, {"after_train_h": [3.0, 4.0]}, {"after_train_h": good})
  with pytest.warns(RuntimeWarning, match="histogram.*boundaries"):
    result, weights = aggregate_metrics([m1, m2])
  assert weights == [0.0, 1.0]
  assert result.histogram_edges["after_train_h"] == good
  assert result.histograms["after_train_h"] == [3.0, 4.0]


def test_aggregate_metrics_invalid_edges_do_not_contribute_to_an_index_axis():
  m1 = MetricsBundle({"acc_avg": 0.9}, {"after_train_h": [1.0, 2.0]}, {"after_train_h": [1.0, 1.0, 0.0]})
  m2 = MetricsBundle({"acc_avg": 0.7}, {"after_train_h": [3.0, 4.0]})
  with pytest.warns(RuntimeWarning, match="histogram.*boundaries"):
    result, weights = aggregate_metrics([m1, m2])
  assert weights == [0.0, 1.0]
  edges = result.histogram_edges or {}
  assert "after_train_h" not in edges
  assert result.histograms["after_train_h"] == [3.0, 4.0]
  assert result.scalars["acc"] == pytest.approx(0.7)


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


# --- track_avg weight: record-weighted local mean ---

def test_track_avg_weight_ragged_final_batch():
  m = Metrics()
  ctx = EvalContext(4)
  m.track_avg("loss", 1.0, ctx, 6.0)
  m.track_avg("loss", 0.0, ctx, 4.0)
  result = m.collect()
  # weighted by record count: (1*6 + 0*4) / 10 = 0.6; unweighted mean would give 0.5
  assert result.scalars["after_train_loss_avg"] == pytest.approx(0.6)
  assert result.avg_weights["after_train_loss_avg"] == pytest.approx(10.0)


# --- collect().avg_weights ---


def test_collect_avg_weights_absent_for_bundle_with_no_avg_keys():
  m = Metrics()
  m.track_sum("count", 5.0, EvalContext(4))
  bundle = m.collect()
  assert bundle.avg_weights == {}


# --- aggregate_metrics: weighted _avg pooling across agents ---

def test_aggregate_avg_pools_by_weight_not_mean_of_means():
  a = Metrics()
  a.track_avg("loss", 1.0, EvalContext(4), 4.0)
  b = Metrics()
  b.track_avg("loss", 0.0, EvalContext(4), 12.0)
  result, _ = aggregate_metrics([a.collect(), b.collect()])
  # weighted pooling: (1*4 + 0*12) / 16 = 0.25; mean-of-means would wrongly give 0.5
  assert result.scalars["after_train_loss"] == pytest.approx(0.25)


def test_aggregate_avg_default_weight_pools_by_call_count():
  a = Metrics()
  a.track_avg("loss", 1.0, EvalContext(4))
  b = Metrics()
  b.track_avg("loss", 0.0, EvalContext(4))
  b.track_avg("loss", 0.0, EvalContext(4))
  result, _ = aggregate_metrics([a.collect(), b.collect()])
  # default weight=1.0 pools by call count: (1*1 + 0*2) / 3 = 1/3, not equal-weight 0.5
  assert result.scalars["after_train_loss"] == pytest.approx(1.0 / 3.0)


def test_aggregate_avg_mixed_avg_weights_without_other_shared_metrics_raises():
  a = Metrics()
  a.track_avg("loss", 1.0, EvalContext(4))
  m2 = MetricsBundle(scalars={"after_train_loss_avg": 0.5}, histograms={})
  with pytest.raises(ValueError, match=r"no compatible metric keys"):
    aggregate_metrics([a.collect(), m2])


# --- aggregate_metrics: ragged scalar key set ---

def test_aggregate_scalar_ragged_key_set_keeps_shared_metrics():
  m1 = MetricsBundle(scalars={"after_train_n_sum": 5.0, "after_train_extra_sum": 1.0}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_n_sum": 3.0}, histograms={})
  with pytest.warns(RuntimeWarning, match="omitted.*after_train_extra_sum"):
    result, weights = aggregate_metrics([m1, m2])
  assert result.scalars == {"after_train_n": 8.0}
  assert weights == [5.0, 3.0]


# --- _weight_n_base requires a _sum reduction ---

def test_weight_n_base_ignores_non_sum_n_falls_back_to_uniform():
  m1 = MetricsBundle(scalars={"after_train_n_avg": 5.0}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_n_avg": 5.0}, histograms={})
  _, weights = aggregate_metrics([m1, m2])
  assert weights == [1.0, 1.0]


# --- aggregate_metrics: zero total weight never yields nan ---

def test_pooled_avg_all_zero_weight_returns_zero_not_nan():
  a = Metrics()
  a.track_avg("loss", 5.0, EvalContext(4), 0.0)
  b = Metrics()
  b.track_avg("loss", 3.0, EvalContext(4), 0.0)
  result, _ = aggregate_metrics([a.collect(), b.collect()])
  assert result.scalars["after_train_loss"] == 0.0
  assert not math.isnan(result.scalars["after_train_loss"])


def test_pooled_avg_zero_weight_agent_does_not_poison_healthy_peer():
  a = Metrics()
  a.track_avg("loss", 0.0, EvalContext(4), 0.0)
  b = Metrics()
  b.track_avg("loss", 2.0, EvalContext(4), 10.0)
  result, _ = aggregate_metrics([a.collect(), b.collect()])
  assert result.scalars["after_train_loss"] == pytest.approx(2.0)


# --- MetricsBundle.__add__ merges avg_weights ---

def test_metricsbundle_add_merges_avg_weights():
  a = MetricsBundle({"x_avg": 1.0}, {}, None, {"x_avg": 3.0})
  b = MetricsBundle({"y_avg": 2.0}, {}, None, {"y_avg": 4.0})
  c = a + b
  assert c.avg_weights == {"x_avg": 3.0, "y_avg": 4.0}


def test_metricsbundle_add_with_none_avg_weights_is_safe():
  a = MetricsBundle({"x_avg": 1.0}, {}, None, {"x_avg": 3.0})
  b = MetricsBundle({"y_avg": 2.0}, {})
  c = a + b
  assert c.avg_weights == {"x_avg": 3.0}


def test_metricsbundle_add_classification_metrics_idiom_keeps_avg_weights():
  m = Metrics()
  m.track_avg("auc", 0.9, EvalContext(4))
  metrics = m.collect()
  metrics += classification_metrics(metrics)
  assert metrics.avg_weights["after_train_auc_avg"] == pytest.approx(1.0)


# --- track_avg weight under TorchScript ---

def test_track_avg_weight_torchscript():
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = Metrics()
      self.fc = nn.Linear(2, 1)

    @torch.jit.export
    def eval_step(self, value: float, weight: float, stage: int) -> None:
      self.metrics.track_avg("loss", value, EvalContext(stage), weight)

    @torch.jit.export
    def dump(self) -> MetricsBundle:
      return self.metrics.collect()

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x)

  m = torch.jit.script(Model())
  m.eval_step(1.0, 6.0, 4)
  m.eval_step(0.0, 4.0, 4)
  result = m.dump()
  assert result.scalars["after_train_loss_avg"] == pytest.approx(0.6)


# --- track_avg: weight validation at the call site ---

def test_track_avg_negative_weight_raises():
  m = Metrics()
  with pytest.raises(ValueError, match="non-negative for metric loss"):
    m.track_avg("loss", 1.0, EvalContext(4), -1.0)


def test_track_avg_inf_weight_raises():
  m = Metrics()
  with pytest.raises(ValueError, match="finite.*for metric loss"):
    m.track_avg("loss", 1.0, EvalContext(4), float("inf"))


def test_track_avg_negative_inf_weight_raises():
  m = Metrics()
  with pytest.raises(ValueError, match="finite.*for metric loss"):
    m.track_avg("loss", 1.0, EvalContext(4), float("-inf"))


def test_track_avg_nan_weight_raises():
  m = Metrics()
  with pytest.raises(ValueError, match="finite.*for metric loss"):
    m.track_avg("loss", 1.0, EvalContext(4), float("nan"))


# --- track_avg weight validation under TorchScript ---

def test_track_avg_weight_torchscript_rejects_zero_count_division():
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = Metrics()
      self.fc = nn.Linear(2, 1)

    @torch.jit.export
    def eval_step(self, value: float, n: float, stage: int) -> None:
      # 1.0 / 0.0 is inf under TorchScript rather than raising, so the divide must
      # happen inside the scripted method for track_avg's own guard to fire
      weight = 1.0 / n
      self.metrics.track_avg("loss", value, EvalContext(stage), weight)

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x)

  m = torch.jit.script(Model())
  # a raise inside scripted code surfaces as torch.jit.Error, not ValueError
  with pytest.raises(torch.jit.Error, match="finite and non-negative"):
    m.eval_step(1.0, 0.0, 4)


# --- _pooled_avg: reject non-finite/negative agent-supplied weights ---

def test_pooled_avg_rejects_negative_agent_weight_pinning_former_out_of_range_pool():
  # historical bug: weights +10/-9 over values 1.0/0.0 pooled to 10.0, outside every contribution's range
  a = MetricsBundle(scalars={"after_train_loss_avg": 1.0}, histograms={}, avg_weights={"after_train_loss_avg": 10.0})
  b = MetricsBundle(scalars={"after_train_loss_avg": 0.0}, histograms={}, avg_weights={"after_train_loss_avg": -9.0})
  with pytest.warns(RuntimeWarning, match=r"1: .*avg weight.*-9"):
    result, weights = aggregate_metrics([a, b])
  assert result.scalars == {"after_train_loss": 1.0}
  assert weights == [1.0, 0.0]


def test_pooled_avg_rejects_infinite_agent_weight():
  a = MetricsBundle(
    scalars={"after_train_loss_avg": 1.0}, histograms={},
    avg_weights={"after_train_loss_avg": float("inf")},
  )
  b = MetricsBundle(scalars={"after_train_loss_avg": 0.0}, histograms={}, avg_weights={"after_train_loss_avg": 1.0})
  with pytest.warns(RuntimeWarning, match=r"0: .*avg weight.*inf"):
    result, weights = aggregate_metrics([a, b])
  assert result.scalars == {"after_train_loss": 0.0}
  assert weights == [0.0, 1.0]


# --- _require_uniform_keys: error attribution in populations > 2 ---

def test_schema_minority_warning_names_the_bundle_with_the_extra_key():
  m0 = MetricsBundle(scalars={"after_train_n_sum": 5.0}, histograms={})
  m1 = MetricsBundle(scalars={"after_train_n_sum": 5.0}, histograms={})
  m2 = MetricsBundle(scalars={"after_train_n_sum": 5.0, "after_train_extra_sum": 1.0}, histograms={})
  with pytest.warns(RuntimeWarning, match="2: .*majority metric keys"):
    result, weights = aggregate_metrics([m0, m1, m2])
  assert result.scalars == {"after_train_n": 10.0}
  assert weights == [5.0, 5.0, 0.0]


# --- aggregate_metrics: empty input ---

def test_aggregate_metrics_empty_list_returns_empty_bundle_and_weights():
  result, weights = aggregate_metrics([])
  assert result.scalars == {}
  assert result.histograms == {}
  assert weights == []


# --- aggregate_metrics: ragged avg_weights key set ---

def test_aggregate_avg_weight_ragged_key_set_raises():
  m1 = MetricsBundle(scalars={"after_train_loss_avg": 1.0}, histograms={}, avg_weights={"after_train_loss_avg": 4.0})
  m2 = MetricsBundle(scalars={"after_train_loss_avg": 0.0}, histograms={}, avg_weights={})
  with pytest.raises(ValueError, match=r"no compatible metric keys"):
    aggregate_metrics([m1, m2])


# --- _require_uniform_keys: bounded error message ---

def test_omitted_metric_warning_truncates_many_and_long_keys():
  long_key = "0" + "x" * 100 + "_sum"
  extra_keys = [long_key] + [f"extra_key_{i}_sum" for i in range(15)]
  m1 = MetricsBundle(scalars={"n_sum": 1.0, **{k: 1.0 for k in extra_keys}}, histograms={})
  m2 = MetricsBundle(scalars={"n_sum": 1.0}, histograms={})
  with pytest.warns(RuntimeWarning, match="omitted") as reported:
    result, weights = aggregate_metrics([m1, m2])
  assert result.scalars == {"n": 2.0}
  assert weights == [1.0, 1.0]
  message = str(reported[0].message)
  assert long_key not in message
  assert long_key[:64] in message
  assert "(+6 more keys)" in message
  assert len(message) < 3000


# --- stage-0 groups: EvalStage.NONE / Flow.Evaluate carry no stage prefix ---

_BINARY_KEYS = ("accuracy", "precision", "recall", "f1", "fpr", "fnr", "tnr")


def _binary_bundle(prefix, n, tp, fp, tn, fn, hist=None):
  counts = (("n", n), ("tp", tp), ("fp", fp), ("tn", tn), ("fn", fn))
  return MetricsBundle(
    scalars={f"{prefix}{name}_sum": float(v) for name, v in counts},
    histograms={f"{prefix}{name}": v for name, v in (hist or {}).items()},
  )


def test_flow_evaluate_end_to_end_derives_metrics():
  m = BinaryMetrics()
  m.update(torch.tensor([2.0, 2.0, -2.0, -2.0]), torch.tensor([1.0, 0.0, 0.0, 1.0]), EvalContext(0))
  agg, weights = aggregate_metrics([m.collect()])
  agg += classification_metrics(agg)
  assert agg.scalars["n"] == pytest.approx(4.0)
  assert agg.scalars["accuracy"] == pytest.approx(0.5)
  assert weights == [pytest.approx(4.0)]


def test_classification_metrics_derives_unprefixed_stage_group():
  agg, weights = aggregate_metrics([
    _binary_bundle("", 4, 1, 1, 1, 1),
    _binary_bundle("", 12, 5, 1, 5, 1),
  ])
  derived = classification_metrics(agg)
  assert derived.scalars["accuracy"] == pytest.approx(0.75)
  assert derived.scalars["precision"] == pytest.approx(0.75)
  assert derived.scalars["recall"] == pytest.approx(0.75)
  assert derived.scalars["f1"] == pytest.approx(0.75)
  assert derived.scalars["fpr"] == pytest.approx(0.25)
  assert derived.scalars["fnr"] == pytest.approx(0.25)
  assert derived.scalars["tnr"] == pytest.approx(0.75)
  # stage-0 counts are still a valid FedAvg weight base
  assert weights == [pytest.approx(4.0), pytest.approx(12.0)]


def test_classification_metrics_reads_unprefixed_roc_histograms():
  agg, _ = aggregate_metrics([
    _binary_bundle("", 4, 2, 0, 2, 0, hist={"roc_pos": [0.0, 2.0], "roc_neg": [2.0, 0.0]}),
  ])
  derived = classification_metrics(agg, target_tpr=0.5)
  assert derived.scalars["roc_auc"] == pytest.approx(1.0)
  assert derived.scalars["pr_auc"] == pytest.approx(1.0)
  assert derived.scalars["tuned_tpr"] == pytest.approx(1.0)
  assert "tuned_threshold" in derived.scalars


def test_multiclass_metrics_derives_unprefixed_stage_group():
  agg, _ = aggregate_metrics([MetricsBundle(scalars={
    "n_sum": 10.0, "correct_sum": 8.0,
    "tp_0_sum": 4.0, "fp_0_sum": 1.0, "fn_0_sum": 1.0,
    "tp_1_sum": 4.0, "fp_1_sum": 1.0, "fn_1_sum": 1.0,
  }, histograms={})])
  derived = multiclass_metrics(agg, 2)
  assert derived.scalars["accuracy"] == pytest.approx(0.8)
  assert derived.scalars["precision_0"] == pytest.approx(0.8)
  assert derived.scalars["recall_1"] == pytest.approx(0.8)
  assert derived.scalars["macro_f1"] == pytest.approx(0.8)


def test_regression_metrics_derives_unprefixed_stage_group():
  agg, _ = aggregate_metrics([MetricsBundle(scalars={
    "n_sum": 4.0, "se_sum": 4.0, "ae_sum": 4.0,
    "target_sum_sum": 8.0, "target_sq_sum_sum": 24.0,
  }, histograms={})])
  derived = regression_metrics(agg)
  assert derived.scalars["mse"] == pytest.approx(1.0)
  assert derived.scalars["mae"] == pytest.approx(1.0)
  assert derived.scalars["r2"] == pytest.approx(0.5)


def test_stage_0_derivation_matches_prefixed_derivation():
  counts = (16, 6, 2, 6, 2)
  hist = {"roc_pos": [1.0, 5.0], "roc_neg": [5.0, 1.0]}
  plain = classification_metrics(aggregate_metrics([_binary_bundle("", *counts, hist=hist)])[0])
  staged = classification_metrics(
    aggregate_metrics([_binary_bundle("after_train_", *counts, hist=hist)])[0]
  )
  assert {f"after_train_{k}": v for k, v in plain.scalars.items()} == staged.scalars


def test_stage_0_and_prefixed_groups_derive_independently():
  agg, _ = aggregate_metrics([MetricsBundle(scalars={
    **_binary_bundle("", 16, 6, 2, 6, 2).scalars,
    **_binary_bundle("after_train_", 8, 8, 0, 0, 0).scalars,
  }, histograms={})])
  derived = classification_metrics(agg)
  assert derived.scalars["accuracy"] == pytest.approx(0.75)
  assert derived.scalars["after_train_accuracy"] == pytest.approx(1.0)


def test_unprefixed_non_count_metric_creates_no_stage_0_group():
  m = Metrics()
  m.track_avg("train_loss", 0.5, EvalContext(0))
  bm = BinaryMetrics()
  bm.update(torch.tensor([2.0, -2.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  agg, weights = aggregate_metrics([m.collect() + bm.collect()])
  derived = classification_metrics(agg)
  assert set(derived.scalars) == {f"after_train_{k}" for k in _BINARY_KEYS}
  assert weights == [pytest.approx(2.0)]


# --- reserved names: each accumulator rejects exactly its own ---

def test_binary_metrics_rejects_all_own_reserved_names():
  m = BinaryMetrics()
  for name in m._reserved:
    with pytest.raises(ValueError, match=f"'{name}'"):
      m.track_sum(name, 1.0, EvalContext(4))


def test_multiclass_metrics_rejects_all_own_reserved_names():
  m = MulticlassMetrics(num_classes=3)
  for name in m._reserved:
    with pytest.raises(ValueError, match=f"'{name}'"):
      m.track_sum(name, 1.0, EvalContext(4))


def test_regression_metrics_rejects_all_own_reserved_names():
  m = RegressionMetrics()
  for name in m._reserved:
    with pytest.raises(ValueError, match=f"'{name}'"):
      m.track_sum(name, 1.0, EvalContext(4))


def test_regression_metrics_allows_non_reserved_custom_name():
  m = RegressionMetrics()
  m.update(torch.tensor([1.0]), torch.tensor([2.0]), EvalContext(4))
  m.track_avg("mape", 0.5, EvalContext(4))
  result = m.collect()
  assert "after_train_se_sum" in result.scalars
  assert result.scalars["after_train_mape_avg"] == pytest.approx(0.5)


# --- base Metrics reserves nothing: the documented FedAvg weight base ---

def test_base_metrics_reserves_nothing_for_fedavg_weight_names():
  m = Metrics()
  m.track_sum("n", 1.0, EvalContext(4))
  m.track_sum("correct", 1.0, EvalContext(4))
  m.track_sum("se", 1.0, EvalContext(4))
  result = m.collect()
  assert result.scalars["after_train_n_sum"] == 1.0
  assert result.scalars["after_train_correct_sum"] == 1.0
  assert result.scalars["after_train_se_sum"] == 1.0


# --- MulticlassMetrics: per-class reservation scales with num_classes ---

def test_multiclass_reservation_scales_with_num_classes_legal_below_range():
  m = MulticlassMetrics(num_classes=3)
  m.track_sum("tp_5", 1.0, EvalContext(4))
  result = m.collect()
  assert result.scalars["after_train_tp_5_sum"] == 1.0


# --- stage-prefix rejection applies to every public track_* method ---

def test_track_avg_rejects_stage_prefixed_name():
  m = Metrics()
  with pytest.raises(ValueError):
    m.track_avg("before_train_loss", 1.0, EvalContext(0))


def test_track_sum_rejects_stage_prefixed_name():
  m = Metrics()
  with pytest.raises(ValueError, match=r"'after_train_count'"):
    m.track_sum("after_train_count", 1.0, EvalContext(0))


def test_track_min_rejects_stage_prefixed_name():
  m = Metrics()
  with pytest.raises(ValueError):
    m.track_min("after_epoch_loss", 1.0, EvalContext(0))


def test_track_max_rejects_stage_prefixed_name():
  m = Metrics()
  with pytest.raises(ValueError):
    m.track_max("before_train_grad", 1.0, EvalContext(0))


def test_track_histogram_rejects_stage_prefixed_name():
  m = Metrics()
  with pytest.raises(ValueError):
    m.track_histogram("after_train_feat", [1.0, 2.0], EvalContext(0))


def test_track_sum_allows_name_containing_but_not_starting_with_stage_prefix():
  m = Metrics()
  m.track_sum("loss_after_train_x", 1.0, EvalContext(0))
  result = m.collect()
  assert "loss_after_train_x_sum" in result.scalars


# --- BinaryMetrics: roc_pos/roc_neg stay reserved regardless of auc_bins ---

def test_binary_metrics_reserves_roc_names_when_auc_bins_zero():
  m = BinaryMetrics(auc_bins=0)
  for name in ("roc_pos", "roc_neg"):
    with pytest.raises(ValueError):
      m.track_sum(name, 1.0, EvalContext(4))


def test_binary_metrics_reserves_roc_names_when_auc_bins_nonzero():
  m = BinaryMetrics(auc_bins=4)
  for name in ("roc_pos", "roc_neg"):
    with pytest.raises(ValueError):
      m.track_sum(name, 1.0, EvalContext(4))


# --- drift guard: update() must write exactly the names _reserved advertises ---

def _update_derived_names(m: Metrics, *update_args) -> set:
  # what update() actually writes, independent of what _reserved claims
  m.update(*update_args, EvalContext(4))
  bundle = m.collect()
  names = set()
  for key in bundle.scalars:
    base = key[len("after_train_"):] if key.startswith("after_train_") else key
    names.add(base[:-len("_sum")] if base.endswith("_sum") else base)
  for key in bundle.histograms:
    names.add(key[len("after_train_"):] if key.startswith("after_train_") else key)
  return names


def test_binary_update_writes_exactly_its_reserved_names():
  m = BinaryMetrics(auc_bins=4)
  derived = _update_derived_names(m, torch.tensor([5.0, -5.0]), torch.tensor([1.0, 0.0]))
  assert derived == set(m._reserved)


def test_multiclass_update_writes_exactly_its_reserved_names():
  m = MulticlassMetrics(num_classes=3)
  logits = torch.tensor([[10.0, 0.0, 0.0], [0.0, 10.0, 0.0], [0.0, 0.0, 10.0]])
  derived = _update_derived_names(m, logits, torch.tensor([0, 1, 2]))
  assert derived == set(m._reserved)


def test_regression_update_writes_exactly_its_reserved_names():
  m = RegressionMetrics()
  derived = _update_derived_names(m, torch.tensor([1.0, 2.0]), torch.tensor([1.5, 2.5]))
  assert derived == set(m._reserved)


# --- regression guard: the three originally-reported collisions now raise ---

def test_originally_reported_collisions_now_raise():
  binary = BinaryMetrics()
  binary.update(torch.tensor([10.0, -10.0]), torch.tensor([1.0, 0.0]), EvalContext(4))
  with pytest.raises(ValueError):
    binary.track_sum("n", 998.0, EvalContext(4))

  multiclass = MulticlassMetrics(num_classes=2)
  multiclass.update(torch.tensor([[10.0, 0.0], [0.0, 10.0]]), torch.tensor([0, 1]), EvalContext(4))
  with pytest.raises(ValueError):
    multiclass.track_sum("correct", 1000.0, EvalContext(4))

  with pytest.raises(ValueError):
    Metrics().track_sum("after_train_loss", 5.0, EvalContext(0))


# --- track_avg: weight validation coexists with the new name check ---

def test_track_avg_weight_validation_still_fires_after_name_check_passes():
  m = BinaryMetrics()
  with pytest.raises(ValueError, match="non-negative for metric auc"):
    m.track_avg("auc", 1.0, EvalContext(4), -1.0)


def test_track_avg_reserved_name_check_fires_before_weight_check():
  m = BinaryMetrics()
  with pytest.raises(ValueError, match="reserved"):
    m.track_avg("n", 1.0, EvalContext(4), -1.0)


# --- reserved-name / stage-prefix validation fires under TorchScript too ---

def test_track_sum_validation_raises_under_torchscript():
  class Model(nn.Module):
    def __init__(self):
      super().__init__()
      self.metrics = BinaryMetrics()
      self.fc = nn.Linear(2, 1)

    @torch.jit.export
    def eval_reserved(self, value: float, stage: int) -> None:
      self.metrics.track_sum("n", value, EvalContext(stage))

    @torch.jit.export
    def eval_stage_prefixed(self, value: float, stage: int) -> None:
      self.metrics.track_sum("after_train_loss", value, EvalContext(stage))

    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return self.fc(x)

  m = torch.jit.script(Model())
  # a raise inside scripted code surfaces as torch.jit.Error, not ValueError
  with pytest.raises(torch.jit.Error, match="reserved"):
    m.eval_reserved(1.0, 4)
  with pytest.raises(torch.jit.Error, match="stage prefix"):
    m.eval_stage_prefixed(1.0, 0)


# --- metric groups are located only by real stage prefixes and real counts ---

def _agg(scalars):
  return aggregate_metrics([MetricsBundle(scalars=scalars, histograms={})])[0]


def test_prefixes_with_ignores_names_that_merely_end_in_n():
  # "train_n" is a user count, not a "train_" stage group
  assert _prefixes_with({"train_n": 1.0, "after_train_n": 1.0}, "n") == ["after_train_"]


def test_prefixes_with_accepts_every_stage_prefix_stage_prefix_can_emit():
  keys = {"n": 1.0, "before_train_n": 1.0, "after_train_n": 1.0,
          "after_epoch_n": 1.0, "after_epoch_7_n": 1.0}
  assert _prefixes_with(keys, "n") == [
    "", "after_epoch_", "after_epoch_7_", "after_train_", "before_train_",
  ]


def test_user_count_ending_in_n_fabricates_no_metrics():
  derived = classification_metrics(_agg({
    "train_n_sum": 1000.0, "after_train_n_sum": 4.0, "after_train_tp_sum": 2.0,
    "after_train_fp_sum": 1.0, "after_train_tn_sum": 1.0, "after_train_fn_sum": 0.0,
  }))
  assert not [k for k in derived.scalars if k.startswith("train_")]


def test_bare_fedavg_n_alone_derives_nothing():
  # a plain Metrics track_sum("n", ...) is a weight base, not a confusion group
  assert classification_metrics(_agg({"n_sum": 500.0})).scalars == {}
  assert multiclass_metrics(_agg({"n_sum": 500.0}), 2).scalars == {}
  assert regression_metrics(_agg({"n_sum": 500.0})).scalars == {}


def test_fedavg_n_coexists_with_a_real_prefixed_group():
  derived = classification_metrics(_agg({
    "n_sum": 500.0, "after_train_n_sum": 4.0, "after_train_tp_sum": 2.0,
    "after_train_fp_sum": 1.0, "after_train_tn_sum": 1.0, "after_train_fn_sum": 0.0,
  }))
  assert set(derived.scalars) == {f"after_train_{k}" for k in _BINARY_KEYS}


def test_stage_0_group_with_real_counts_still_derives():
  derived = classification_metrics(_agg({
    "n_sum": 16.0, "tp_sum": 6.0, "fp_sum": 2.0, "tn_sum": 6.0, "fn_sum": 2.0,
  }))
  assert derived.scalars["accuracy"] == pytest.approx(0.75)


# --- reading a bundle back ---

def _read_back() -> MetricsBundle:
  m = Metrics().register(avg=["acc"], sum=["hits"], histogram={"classes": [0.0, 1.0, 2.0]})
  for ctx in (EvalContext(4), EvalContext(1), EvalContext(2, 0)):
    m.track("acc", 0.5, ctx, 2.0)
    m.track("hits", 3.0, ctx)
    m.track("classes", [1.0, 2.0], ctx)
  m.track_avg("loss", 0.25, EvalContext(0), 10.0)
  return m.collect()


def test_a_score_reads_back_by_name_without_its_suffix():
  bundle = _read_back()
  assert bundle.after_train("acc") == pytest.approx(0.5)
  assert bundle.after_train("hits") == 3.0
  assert bundle.before_train("acc") == pytest.approx(0.5)
  assert bundle.after_epoch("acc", 0) == pytest.approx(0.5)
  assert bundle.overall("loss") == pytest.approx(0.25)


def _two_epochs() -> MetricsBundle:
  m = Metrics().register(avg=["acc"], histogram={"classes": [0.0, 1.0, 2.0]})
  m.track("acc", 0.4, EvalContext(2, 0))
  m.track("classes", [1.0, 0.0], EvalContext(2, 0))
  m.track("acc", 0.9, EvalContext(2, 1))
  m.track("classes", [0.0, 5.0], EvalContext(2, 1))
  return m.collect()


def test_after_epoch_requires_the_epoch_it_reads():
  bundle = _two_epochs()
  assert bundle.after_epoch("acc", 1) == pytest.approx(0.9)
  assert bundle.after_epoch("acc", 0) == pytest.approx(0.4)
  with pytest.raises(TypeError):
    bundle.after_epoch("acc")
  with pytest.raises(ValueError, match="epoch="):
    bundle.scalar("acc", "after_epoch")


def test_the_after_epoch_stage_lists_one_epochs_names_without_its_number():
  assert _two_epochs().names("after_epoch", 1) == ["acc"]
  assert _two_epochs().histogram_names("after_epoch", 1) == ["classes"]
  with pytest.raises(ValueError, match="epoch="):
    _two_epochs().names("after_epoch")


def test_a_histogram_and_its_edges_read_back_from_one_epoch_too():
  bundle = _two_epochs()
  assert bundle.histogram("classes", "after_epoch", 1) == [0.0, 5.0]
  assert bundle.edges("classes", "after_epoch", 1) == [0.0, 1.0, 2.0]


def test_a_missing_epoch_score_names_the_epoch_it_looked_in():
  with pytest.raises(KeyError, match="after_epoch_1_"):
    _two_epochs().after_epoch("nope", 1)


def test_an_unnumbered_epoch_stage_reads_back_with_a_negative_epoch():
  m = Metrics().register(avg=["acc"])
  m.track("acc", 0.3, EvalContext(2))
  assert m.collect().after_epoch("acc", -1) == pytest.approx(0.3)


def test_the_same_names_read_back_after_aggregation():
  merged, _ = aggregate_metrics([_read_back(), _read_back()])
  assert merged.after_train("acc") == pytest.approx(0.5)
  assert merged.after_train("hits") == 6.0
  assert merged.histogram("classes") == [2.0, 4.0]


def test_a_missing_score_says_what_was_reported():
  with pytest.raises(KeyError, match="acc, hits"):
    _read_back().after_train("nope")


def test_a_stage_prefixed_key_is_not_the_rounds_own():
  bundle = _read_back()
  assert bundle.names("overall") == ["loss"]
  assert bundle.names() == ["acc", "hits"]
  assert bundle.histogram_names() == ["classes"]


def test_a_histogram_carries_its_edges_back():
  bundle = _read_back()
  assert bundle.histogram("classes") == [1.0, 2.0]
  assert bundle.edges("classes") == [0.0, 1.0, 2.0]
  assert bundle.edges("classes", "before_train") == [0.0, 1.0, 2.0]


def test_reading_a_stage_that_does_not_exist_raises():
  with pytest.raises(ValueError, match="is not a stage"):
    _read_back().scalar("acc", "at_the_end")


def test_an_epoch_only_names_the_after_epoch_stage():
  with pytest.raises(ValueError, match="epoch="):
    _read_back().scalar("acc", "after_train", epoch=0)
