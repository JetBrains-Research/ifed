import itertools

import pytest
import torch

import ifed


def _agent(rows, score, extra=None):
  scalars = {"n_sum": float(rows), "acc_avg": float(score)}
  scalars.update(extra or {})
  return ifed.AgentState(
    params={"w": torch.tensor([float(rows)])},
    metrics=ifed.MetricsBundle(scalars, {}, avg_weights={"acc_avg": float(rows)}),
  )


@pytest.mark.parametrize("order", [(0, 1), (1, 0)])
@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
def test_two_agent_schema_tie_pools_shared_metrics_without_skipping_agents(strategy, order):
  agents = [_agent(100, 1), _agent(1, 0, {"extra_sum": 999.0})]
  options = {} if strategy is ifed.MetricAgg else {"weighted": True}
  with pytest.warns(RuntimeWarning, match="omitted.*extra_sum") as reported:
    result = strategy(max_skipped_share=0.0, **options).aggregate(
      [agents[i] for i in order], agent_schema=ifed.AgentSchema(ifed.AgentState))
  assert len(reported) == 1
  assert result.metrics.scalars == pytest.approx({"n": 101.0, "acc": 100.0 / 101.0})
  if result.params is not None:
    assert result.params["w"].item() == pytest.approx(10001.0 / 101.0)


@pytest.mark.parametrize("order", list(itertools.permutations(range(4))))
def test_equal_schema_groups_pool_shared_metrics_independently_of_agent_order(order):
  agents = [_agent(2, 1), _agent(2, 1),
            _agent(1, 0, {"extra_sum": 999.0}), _agent(1, 0, {"extra_sum": 999.0})]
  with pytest.warns(RuntimeWarning, match="omitted.*extra_sum"):
    result, weights = ifed.aggregate_metrics([agents[i].metrics for i in order])
  assert result.scalars == pytest.approx({"n": 6.0, "acc": 2.0 / 3.0})
  assert weights == [float([2, 2, 1, 1][i]) for i in order]


def test_a_registered_metric_missing_on_one_shard_is_omitted_without_losing_shared_metrics():
  agents = [_agent(100, 1, {"rare_class_avg": 0.8}), _agent(200, 0.5)]
  agents[0] = agents[0]._replace(metrics=agents[0].metrics._replace(
    avg_weights={"acc_avg": 100.0, "rare_class_avg": 50.0}))
  schema = ifed.AgentSchema(ifed.AgentState, metrics={"acc": "avg", "rare_class": "avg"})
  with pytest.warns(RuntimeWarning, match="omitted.*rare_class_avg"):
    result = ifed.MetricAgg(max_skipped_share=0.0).aggregate(agents, agent_schema=schema)
  assert result.metrics.scalars == pytest.approx({"n": 300.0, "acc": 2.0 / 3.0})


def test_a_smaller_schema_group_cannot_erase_the_metrics_of_tied_largest_groups():
  agents = [_agent(2, 1), _agent(2, 1),
            _agent(1, 0, {"extra_sum": 999.0}), _agent(1, 0, {"extra_sum": 999.0})]
  agents.append(ifed.AgentState(params=None, metrics=ifed.MetricsBundle({"unrelated_sum": 1.0}, {})))
  with pytest.warns(RuntimeWarning) as reported:
    result = ifed.MetricAgg(max_skipped_share=0.2).aggregate(
      agents, agent_schema=ifed.AgentSchema(ifed.AgentState))
  assert len(reported) == 2
  assert "4: " in str(reported[0].message)
  assert "omitted" in str(reported[1].message)
  assert result.metrics.scalars == pytest.approx({"n": 6.0, "acc": 2.0 / 3.0})


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("section", ["scalar", "histogram", "avg_weights", "histogram_edges"])
def test_undeclared_metrics_and_orphan_metadata_skip_the_entire_contribution(strategy, section):
  good = _agent(2, 1)
  bad = _agent(100, 0)
  update = {
    "scalar": {"scalars": {**bad.metrics.scalars, "injected_sum": 1.0}},
    "histogram": {"histograms": {"injected": [1.0]}},
    "avg_weights": {"avg_weights": {"acc_avg": 100.0, "injected_avg": 1.0}},
    "histogram_edges": {"histogram_edges": {"injected": [0.0, 1.0]}},
  }[section]
  bad = bad._replace(metrics=bad.metrics._replace(**update))
  schema = ifed.AgentSchema(ifed.AgentState, metrics={"acc": "avg"})
  with pytest.warns(RuntimeWarning, match="1: .*injected"):
    result = strategy().aggregate([good, bad], agent_schema=schema)
  assert result.metrics.scalars == {"n": 2.0, "acc": 1.0}
  assert result.metrics.histograms == {}
  if result.params is not None:
    assert result.params["w"].item() == 2.0
  with pytest.raises(ValueError, match="max_skipped_share=0.0"):
    strategy(max_skipped_share=0.0).aggregate([good, bad], agent_schema=schema)


@pytest.mark.parametrize("section", ["avg_weights", "histogram_edges"])
def test_standalone_pooling_also_rejects_orphan_metadata(section):
  good = _agent(2, 1).metrics
  bad = _agent(100, 0).metrics
  bad = bad._replace(**{section: {"injected": 1.0 if section == "avg_weights" else [0.0, 1.0]}})
  with pytest.warns(RuntimeWarning, match="1: .*injected"):
    result, weights = ifed.aggregate_metrics([good, bad])
  assert result.scalars == {"n": 2.0, "acc": 1.0}
  assert weights == [2.0, 0.0]


def test_inconsistent_average_denominators_omit_only_that_metric():
  weighted = ifed.MetricsBundle({"n_sum": 2.0, "acc_avg": 1.0}, {}, avg_weights={"acc_avg": 2.0})
  unweighted = ifed.MetricsBundle({"n_sum": 3.0, "acc_avg": 0.0}, {})
  with pytest.warns(RuntimeWarning, match="omitted.*acc_avg"):
    result, weights = ifed.aggregate_metrics([weighted, unweighted])
  assert result.scalars == {"n": 5.0}
  assert weights == [2.0, 3.0]


def test_disjoint_metrics_raise_a_bounded_error_instead_of_fabricating_a_result():
  first = ifed.MetricsBundle({"first_sum": 1.0}, {})
  second = ifed.MetricsBundle({"second_sum": 1.0}, {})
  with pytest.raises(ValueError, match="scalar key sets differ"):
    ifed.aggregate_metrics([first, second])


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("declared", [False, True])
@pytest.mark.parametrize("bad_index", [0, 1])
@pytest.mark.parametrize("scalars", [
  {"n": 100.0, "loss": 9.0},
  {"n_sum": 100.0, "loss": 9.0},
  {"n_sum": 100.0, "acc_avg": 0.0, "acc": 9.0},
])
def test_unsuffixed_scalars_skip_metrics_and_parameters(strategy, declared, bad_index, scalars):
  good = _agent(2, 1)
  bad = _agent(100, 0)._replace(metrics=ifed.MetricsBundle(scalars, {}))
  agents = [good]
  agents.insert(bad_index, bad)
  schema = ifed.AgentSchema(ifed.AgentState, metrics={"acc": "avg", "loss": "avg"} if declared else {})
  with pytest.warns(RuntimeWarning, match=rf"{bad_index}: .*without a reduction suffix") as reported:
    result = strategy().aggregate(agents, agent_schema=schema)
  assert len(reported) == 1
  assert result.metrics.scalars == {"n": 2.0, "acc": 1.0}
  if strategy is ifed.MetricAgg:
    assert result.params is None
  else:
    assert result.params["w"].item() == 2.0
  with pytest.raises(ValueError, match="max_skipped_share=0.0"):
    strategy(max_skipped_share=0.0).aggregate(agents, agent_schema=schema)


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("declared", [False, True])
def test_all_unsuffixed_contributions_fail_instead_of_publishing_empty_metrics(strategy, declared):
  bad = _agent(2, 1)._replace(metrics=ifed.MetricsBundle({"n": 2.0, "loss": 0.5}, {}))
  schema = ifed.AgentSchema(ifed.AgentState, metrics={"loss": "avg"} if declared else {})
  with pytest.raises(ValueError, match="without a reduction suffix"):
    strategy().aggregate([bad, bad], agent_schema=schema)


@pytest.mark.parametrize("declared", [False, True])
def test_a_metric_name_can_itself_end_in_reduction_text(declared):
  agent = _agent(2, 1)._replace(metrics=ifed.MetricsBundle({"target_sum_sum": 3.0}, {}))
  schema = ifed.AgentSchema(ifed.AgentState, metrics={"target_sum": "sum"} if declared else {})
  result = ifed.MetricAgg().aggregate([agent, agent], agent_schema=schema)
  assert result.metrics.scalars == {"target_sum": 6.0}


@pytest.mark.filterwarnings("error::RuntimeWarning")
@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("name", ["before_train", "after_train", "after_epoch"])
@pytest.mark.parametrize("order", [(0, 1), (1, 0)])
def test_stage_word_metric_names_keep_the_agents_metrics_and_parameters(strategy, name, order):
  agents = [_agent(2, 1, {name + "_sum": 2.0}), _agent(6, 0.5, {name + "_sum": 6.0})]
  options = {} if strategy is ifed.MetricAgg else {"weighted": True}
  result = strategy(max_skipped_share=0.0, **options).aggregate(
    [agents[i] for i in order], agent_schema=ifed.AgentSchema(ifed.AgentState))
  assert result.metrics.scalars == {"n": 8.0, "acc": 0.625, name: 8.0}
  if strategy is ifed.MetricAgg:
    assert result.params is None
  else:
    assert result.params["w"].item() == 5.0
