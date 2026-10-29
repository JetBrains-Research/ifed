import itertools
import math

import pytest
import torch

import ifed


def _bundle(rows, score, weight):
  return ifed.MetricsBundle(
    {"n_sum": float(rows), "acc_avg": float(score)},
    {"counts": [float(rows)]},
    avg_weights={"acc_avg": float(weight)},
  )


@pytest.mark.parametrize("order", [(0, 1), (1, 0)])
def test_inflated_metric_weight_skips_whole_bundle_and_preserves_weight_alignment(order):
  bundles = [_bundle(100, 1, 100), _bundle(1, 0, 1e300)]
  with pytest.warns(RuntimeWarning, match=rf"{order.index(1)}: .*avg weight.*median.*acc_avg") as reported:
    result, weights = ifed.aggregate_metrics([bundles[i] for i in order])
  assert len(reported) == 1
  assert result.scalars == {"n": 100.0, "acc": 1.0}
  assert result.histograms == {"counts": [100.0]}
  assert weights == [100.0 if i == 0 else 0.0 for i in order]


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("weighted", [True, False])
def test_metric_weight_outlier_cannot_contribute_parameters_or_other_metrics(strategy, weighted):
  options = {} if strategy is ifed.MetricAgg else {"weighted": weighted}
  agents = [
    ifed.AgentState(params={"w": torch.tensor([2.0])}, metrics=_bundle(100, 1, 100)),
    ifed.AgentState(params={"w": torch.tensor([999.0])}, metrics=_bundle(1, 0, 1e300)),
  ]
  with pytest.warns(RuntimeWarning, match="1: .*avg weight.*median.*acc_avg") as reported:
    result = strategy(**options).aggregate(agents, agent_schema=ifed.AgentSchema(ifed.AgentState))
  assert len(reported) == 1
  assert result.metrics.scalars == {"n": 100.0, "acc": 1.0}
  assert result.metrics.histograms == {"counts": [100.0]}
  if result.params is not None:
    assert result.params["w"].item() == 2.0


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
def test_metric_weight_outlier_respects_existing_skip_budget(strategy):
  agents = [
    ifed.AgentState(params={"w": torch.ones(1)}, metrics=_bundle(100, 1, 100)),
    ifed.AgentState(params={"w": torch.ones(1)}, metrics=_bundle(1, 0, 1e300)),
  ]
  with pytest.raises(ValueError, match="skipped 1 of 2.*max_skipped_share=0.0.*avg weight"):
    strategy(max_skipped_share=0.0).aggregate(agents, agent_schema=ifed.AgentSchema(ifed.AgentState))


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd])
def test_parameter_rejections_and_metric_weight_outliers_share_budget_and_original_indices(strategy):
  agents = [
    ifed.AgentState(params={"w": torch.tensor([math.nan])}, metrics=_bundle(1, 0, 1e-300)),
    ifed.AgentState(params={"w": torch.tensor([2.0])}, metrics=_bundle(100, 1, 100)),
    ifed.AgentState(params={"w": torch.tensor([999.0])}, metrics=_bundle(1, 0, 1e300)),
  ]
  schema = ifed.AgentSchema(ifed.AgentState)
  with pytest.warns(RuntimeWarning, match="skipped 2 of 3") as reported:
    result = strategy(max_skipped_share=2 / 3).aggregate(agents, agent_schema=schema)
  assert len(reported) == 1
  message = str(reported[0].message).split(": ", 1)[1]
  assert "0: " in message and "2: " in message and "1: " not in message
  assert "avg weight" in message
  assert result.metrics.scalars == {"n": 100.0, "acc": 1.0}
  with pytest.raises(ValueError, match="skipped 2 of 3.*max_skipped_share=0.5"):
    strategy(max_skipped_share=0.5).aggregate(agents, agent_schema=schema)


def test_metric_weight_threshold_is_strictly_over_a_million_times_lower_median():
  cap = 100.0 * 1e6
  result, weights = ifed.aggregate_metrics([_bundle(100, 1, 100), _bundle(1, 0, cap)])
  assert result.scalars["acc"] == pytest.approx(100.0 / (100.0 + cap))
  assert weights == [100.0, 1.0]
  with pytest.warns(RuntimeWarning, match="avg weight.*median"):
    result, weights = ifed.aggregate_metrics([
      _bundle(100, 1, 100), _bundle(1, 0, math.nextafter(cap, math.inf)),
    ])
  assert result.scalars == {"n": 100.0, "acc": 1.0}
  assert weights == [100.0, 0.0]


@pytest.mark.parametrize("order", list(itertools.permutations(range(3))))
def test_zero_metric_weight_does_not_disable_outlier_detection(order):
  bundles = [_bundle(2, 0, 0), _bundle(100, 1, 100), _bundle(1, 0, 1e300)]
  with pytest.warns(RuntimeWarning, match="avg weight.*median"):
    result, weights = ifed.aggregate_metrics([bundles[i] for i in order])
  assert result.scalars == {"n": 102.0, "acc": 1.0}
  assert weights == [float([2, 100, 0][i]) for i in order]


def test_outlier_caps_are_computed_per_metric():
  bundles = [
    ifed.MetricsBundle({"acc_avg": 1.0, "loss_avg": 2.0}, {},
                       avg_weights={"acc_avg": 100.0, "loss_avg": 1e300}),
    ifed.MetricsBundle({"acc_avg": 0.0, "loss_avg": 4.0}, {},
                       avg_weights={"acc_avg": 200.0, "loss_avg": 1e300}),
  ]
  result, weights = ifed.aggregate_metrics(bundles)
  assert result.scalars == pytest.approx({"acc": 1.0 / 3.0, "loss": 3.0})
  assert weights == [1.0, 1.0]


@pytest.mark.parametrize("count", [1, 2, 3])
def test_comparable_large_finite_weights_and_values_pool_without_overflow(count):
  result, weights = ifed.aggregate_metrics([_bundle(1, 1e308, 1e308)] * count)
  assert math.isfinite(result.scalars["acc"])
  assert result.scalars["acc"] == pytest.approx(1e308)
  assert weights == [1.0] * count


def test_no_surviving_metric_contributions_fails_instead_of_returning_an_empty_average():
  bundles = [
    ifed.MetricsBundle({"acc_avg": 1.0, "loss_avg": 2.0}, {},
                       avg_weights={"acc_avg": 1e300, "loss_avg": 1.0}),
    ifed.MetricsBundle({"acc_avg": 0.0, "loss_avg": 4.0}, {},
                       avg_weights={"acc_avg": 1.0, "loss_avg": 1e300}),
  ]
  with pytest.raises(ValueError, match="no agent metrics.*pool.*avg weight"):
    ifed.aggregate_metrics(bundles)
