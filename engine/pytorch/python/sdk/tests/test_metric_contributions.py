import itertools
from typing import Dict

import pytest
import torch

import ifed
from ifed.compiler import Compiler
from ifed.phases import load_state
from ifed._wire import IFED_MAGIC, as_plain_tuples, write_blob
from ifed_server_abi import ServerAbi


class HistogramRows(ifed.Dataset):
  x = ifed.Float()
  label = ifed.Integer()


class ContributionNet(torch.nn.Module):
  def __init__(self):
    super().__init__()
    self.w = torch.nn.Parameter(torch.ones(1))

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    output = x * self.w
    return torch.cat((output, -output), dim=1)


def scores(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {}


class CustomHistogramMetrics(ifed.Metrics):
  @torch.jit.unused
  def metric_schema(self):
    schema = super().metric_schema()
    schema["age"] = (0.0, 10.0, 20.0)
    return schema


class WrappedStrategy:
  def __init__(self, delegate):
    self.delegate = delegate

  max_skipped_share = 0.5

  def init(self):
    return self.delegate.init()

  def prepare(self, server_state):
    return self.delegate.prepare(server_state)

  def aggregate(self, agent_states: list[ifed.AgentState], *, agent_schema):
    return self.delegate.aggregate(agent_states, agent_schema=agent_schema)

  def finalize(self, aggr_state, inter_state):
    return self.delegate.finalize(aggr_state, inter_state)


@pytest.mark.parametrize("build", ["train", "evaluate"])
def test_plan_validates_metrics_before_calling_a_custom_strategy(build):
  strategy = WrappedStrategy(ifed.MetricAgg())
  kwargs = dict(net=ContributionNet(), source=HistogramRows, target="label",
                metrics=CustomHistogramMetrics().register(avg=["score"]), strategy=strategy)
  if build == "train":
    plan = ifed.build_train(loss=ifed.Loss.cross_entropy, **kwargs)
  else:
    plan = ifed.build_evaluate(evaluate=scores, **kwargs)
  agents = [_agent(100, (0.0, 50.0, 100.0)), _agent(2)]
  if build == "evaluate":
    agents = [state._replace(params={}) for state in agents]
  with pytest.warns(RuntimeWarning, match="different from the plan"):
    result = plan.aggregate(agents)
  assert result.metrics.scalars["n"] == 2.0
  assert not hasattr(strategy.delegate, "_histogram_edges")


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd])
def test_metric_and_parameter_rejections_share_one_budget_and_original_indices(strategy):
  agents = [_agent(2) for _ in range(10)]
  for i in (1, 8):
    agents[i] = _agent(100, (0.0, 50.0, 100.0))
  for i in (1, 3, 6):
    agents[i] = agents[i]._replace(params={"w": torch.tensor([float("nan")])})
  with pytest.warns(RuntimeWarning, match="skipped 4 of 10") as warnings:
    result = _plan(strategy(max_skipped_share=0.4)).aggregate(agents)
  assert len(warnings) == 1
  for i in (1, 3, 6, 8):
    assert f"{i}: " in str(warnings[0].message)
  assert result.metrics.scalars["n"] == 12.0
  assert result.metrics.histograms == {"after_train_age": [12.0, 24.0]}
  assert result.params["w"].item() == 2.0
  with pytest.raises(ValueError, match="skipped 4 of 10.*max_skipped_share=0.3"):
    _plan(strategy(max_skipped_share=0.3)).aggregate(agents)


def test_reduction_does_not_select_again_after_parameter_majority_filtering():
  agents = [_agent(1), _agent(1), _agent(10_000_000)]
  agents += [_agent(10_000)._replace(params={"other": torch.ones(2)}) for _ in range(2)]
  strategy = ifed.FedAvg()
  aggregate = strategy.aggregate
  with pytest.warns(RuntimeWarning, match="skipped 2 of 5") as warnings:
    result = aggregate(agents, agent_schema=ifed.AgentSchema(ifed.AgentState))
  assert len(warnings) == 1
  assert result.metrics.scalars["n"] == 10_000_002.0
  assert result.params["w"].item() == pytest.approx((10_000_000.0 ** 2 + 2.0) / 10_000_002.0)


def test_plan_preserves_custom_aggregate_overrides():
  class Clipped(ifed.FedAvg):
    def aggregate(self, agent_states: list[ifed.AgentState], *, agent_schema):
      result = super().aggregate(agent_states, agent_schema=agent_schema)
      return result._replace(params={key: value.clamp(max=1.0) for key, value in result.params.items()})

  with pytest.warns(RuntimeWarning, match="different from the plan"):
    result = _plan(Clipped()).aggregate([_agent(100, (0.0, 50.0, 100.0)), _agent(2)])
  assert result.params["w"].item() == 1.0
  assert result.metrics.scalars["n"] == 2.0


@pytest.mark.parametrize("build", ["train", "evaluate"])
def test_strategy_without_schema_argument_is_rejected_at_build_time(build):
  class MissingSchema(WrappedStrategy):
    def aggregate(self, agent_states: list[ifed.AgentState]):
      return agent_states[0]

  kwargs = dict(net=ContributionNet(), source=HistogramRows, target="label",
                metrics=ifed.Metrics().register(avg=["score"]),
                strategy=MissingSchema(ifed.MetricAgg()))
  with pytest.raises(ValueError, match="the aggregate phase.*agent_schema"):
    if build == "train":
      ifed.build_train(loss=ifed.Loss.cross_entropy, **kwargs)
    else:
      ifed.build_evaluate(evaluate=scores, **kwargs)


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
def test_strategy_requires_schema_for_direct_aggregation(strategy):
  with pytest.raises(TypeError, match="required keyword-only argument: 'agent_schema'"):
    strategy().aggregate([_agent(2)])


def test_metric_schema_is_an_independent_snapshot_of_declared_histograms():
  metrics = (ifed.Metrics().register(avg=["score"], histogram={"age": [0.0, 10.0, 20.0]})
             .register(histogram=["classes"]))
  schema = metrics.metric_schema()
  assert schema == {"score": "avg", "age": (0.0, 10.0, 20.0), "classes": None}
  schema["age"] = (0.0, 50.0, 100.0)
  assert metrics.metric_schema()["age"] == (0.0, 10.0, 20.0)
  metrics.register(histogram={"age": [0.0, 5.0, 10.0]})
  assert schema["age"] == (0.0, 50.0, 100.0)


@pytest.mark.parametrize("bins", [0, 2, 7])
def test_binary_metric_schema_includes_registered_and_builtin_histograms(bins):
  metrics = ifed.BinaryMetrics(auc_bins=bins).register(histogram=["classes"])
  schema = metrics.metric_schema()
  assert schema["classes"] is None
  metrics.update(torch.tensor([1.0, -1.0]), torch.tensor([1.0, 0.0]), ifed.EvalContext(4))
  emitted = metrics.collect().histogram_edges
  assert {f"after_train_{key}": list(edges) for key, edges in schema.items() if isinstance(edges, tuple)} == emitted
  assert set(schema) == {"n", "tp", "fp", "tn", "fn", "classes"} | ({"roc_pos", "roc_neg"} if bins else set())


def test_builder_uses_custom_metric_schema():
  metrics = CustomHistogramMetrics().register(avg=["score"])
  plan = ifed.build_evaluate(net=torch.nn.Linear(1, 2), source=HistogramRows, target="label",
                             evaluate=scores, metrics=metrics)
  torch.jit.script(plan.model())
  with pytest.warns(RuntimeWarning, match="different from the plan"):
    result = plan.aggregate([_agent(100, (0.0, 50.0, 100.0))._replace(params={}),
                             _agent(2)._replace(params={})])
  assert result.metrics.histograms == {"after_train_age": [2.0, 4.0]}
  assert result.metrics.scalars["n"] == 2.0


def _plan(strategy, edges=(0.0, 10.0, 20.0), metrics=None):
  metrics = metrics if metrics is not None else ifed.Metrics().register(avg=["score"], histogram={"age": list(edges)})
  return ifed.build_train(net=ContributionNet(), source=HistogramRows, target="label",
                          loss=ifed.Loss.cross_entropy, metrics=metrics, strategy=strategy)


def _agent(value, edges=(0.0, 10.0, 20.0), key="after_train_age"):
  return ifed.AgentState(
    params={"w": torch.tensor([float(value)])},
    metrics=ifed.MetricsBundle(
      scalars={"n_sum": float(value), "score_avg": float(value)},
      histograms={key: [float(value), float(value) * 2]},
      histogram_edges={} if edges is None else {key: list(edges)},
      avg_weights={"score_avg": float(value)},
    ),
  )


@pytest.mark.parametrize("build,strategy", [
  ("train", ifed.FedAvg), ("train", ifed.FedSgd),
  ("train", ifed.MetricAgg), ("evaluate", ifed.MetricAgg),
])
def test_built_plans_skip_inflated_metric_weights_with_the_entire_agent_result(build, strategy):
  kwargs = dict(net=ContributionNet(), source=HistogramRows, target="label",
                metrics=CustomHistogramMetrics().register(avg=["score"]), strategy=strategy())
  plan = (ifed.build_train(loss=ifed.Loss.cross_entropy, **kwargs) if build == "train"
          else ifed.build_evaluate(evaluate=scores, **kwargs))
  good = _agent(2)
  bad = _agent(100)
  bad = bad._replace(metrics=bad.metrics._replace(avg_weights={"score_avg": 1e300}))
  agents = [good, bad]
  if build == "evaluate":
    agents = [state._replace(params={}) for state in agents]
  with pytest.warns(RuntimeWarning, match="1: .*avg weight.*median.*score_avg") as reported:
    result = plan.aggregate(agents)
  assert len(reported) == 1
  assert result.metrics.scalars == {"n": 2.0, "score": 2.0}
  assert result.metrics.histograms == {"after_train_age": [2.0, 4.0]}
  if result.params:
    assert result.params["w"].item() == 2.0


def _scalar_agent(value, key):
  return _agent(value)._replace(metrics=ifed.MetricsBundle(
    scalars={"n_sum": float(value), key: float(value)}, histograms={},
  ))


@pytest.mark.parametrize("reduction", ["avg", "sum", "min", "max"])
@pytest.mark.parametrize("prefix", ["", "before_train_", "after_epoch_", "after_epoch_3_", "after_train_"])
def test_scalar_reduction_must_match_the_plan(reduction, prefix):
  metrics = ifed.Metrics().register(**{reduction: ["accuracy"]})
  plan = _plan(ifed.FedAvg(), metrics=metrics)
  good = _scalar_agent(2, prefix + "accuracy_" + reduction)
  bad = _scalar_agent(100, prefix + "accuracy_" + ("sum" if reduction != "sum" else "avg"))
  with pytest.warns(RuntimeWarning, match="scalar.*reduction different from the plan"):
    result = plan.aggregate([bad, good])
  assert result.params["w"].item() == 2.0
  assert result.metrics.scalars == {"n": 2.0, prefix + "accuracy": 2.0}


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
def test_declared_scalar_reduction_wins_over_a_bad_majority(strategy):
  metrics = ifed.Metrics().register(avg=["accuracy"])
  plan = _plan(strategy(max_skipped_share=1.0), metrics=metrics)
  bad = _scalar_agent(100, "accuracy_sum")
  with pytest.warns(RuntimeWarning, match="skipped 2 of 3"):
    result = plan.aggregate([bad, _scalar_agent(2, "accuracy_avg"), bad])
  assert result.metrics.scalars == {"n": 2.0, "accuracy": 2.0}
  with pytest.raises(ValueError, match="no agent metrics it can pool"):
    plan.aggregate([bad, bad])


@pytest.mark.parametrize("key,reason", [
  ("accuracy", "without a reduction suffix"),
  ("target_sum", "reduction different from the plan"),
])
def test_declared_scalar_without_a_reduction_suffix_is_rejected(key, reason):
  plan = _plan(ifed.FedAvg(), metrics=ifed.Metrics().register(avg=[key]))
  with pytest.warns(RuntimeWarning, match=reason):
    result = plan.aggregate([_scalar_agent(100, key), _scalar_agent(2, key + "_avg")])
  assert result.params["w"].item() == 2.0


@pytest.mark.parametrize("as_histogram", [False, True])
def test_scalar_and_histogram_cannot_replace_each_other(as_histogram):
  metrics = ifed.Metrics().register(histogram={"accuracy": [0.0, 1.0, 2.0]}) if as_histogram else ifed.Metrics().register(avg=["accuracy"])
  histogram = _agent(2, (0.0, 1.0, 2.0), "accuracy")
  histogram = histogram._replace(metrics=histogram.metrics._replace(scalars={"n_sum": 2.0}, avg_weights={}))
  scalar = _scalar_agent(2, "accuracy_avg")
  good, bad = (histogram, scalar) if as_histogram else (scalar, histogram)
  with pytest.warns(RuntimeWarning, match="declared scalar|reduction different from the plan"):
    result = _plan(ifed.FedAvg(), metrics=metrics).aggregate([bad, good])
  assert result.metrics.scalars["n"] == 2.0


def test_schema_does_not_require_metrics_from_inactive_evaluation_stages():
  metrics = ifed.Metrics().register(avg=["accuracy"], histogram=["classes"])
  agent = _agent(2)._replace(metrics=ifed.MetricsBundle({"n_sum": 2.0}, {}))
  result = _plan(ifed.FedAvg(), metrics=metrics).aggregate([agent, agent])
  assert result.metrics.scalars == {"n": 4.0}


def test_unweighted_average_keeps_the_avg_wire_reduction():
  metrics = ifed.Metrics().register(avg=["accuracy"], weighted=False)
  assert metrics.metric_schema() == {"accuracy": "avg"}
  result = _plan(ifed.FedAvg(), metrics=metrics).aggregate([
    _scalar_agent(2, "accuracy_avg"), _scalar_agent(4, "accuracy_avg"),
  ])
  assert result.metrics.scalars["accuracy"] == 3.0


@pytest.mark.parametrize("metrics,key", [
  (ifed.BinaryMetrics(), "tp"),
  (ifed.MulticlassMetrics(3), "tp_2"),
  (ifed.RegressionMetrics(), "target_sum"),
])
def test_builtin_scalar_definitions_are_validated(metrics, key):
  schema = metrics.metric_schema()
  assert schema[key] == "sum"
  with pytest.warns(RuntimeWarning, match="reduction different from the plan"):
    result = ifed.MetricAgg().aggregate([
      _scalar_agent(100, "after_train_" + key + "_avg"),
      _scalar_agent(2, "after_train_" + key + "_sum"),
    ], agent_schema=ifed.AgentSchema(ifed.AgentState, metrics=schema))
  assert result.metrics.scalars == {"n": 2.0, "after_train_" + key: 2.0}


def test_scalar_histogram_and_parameter_rejections_share_one_budget():
  metrics = ifed.Metrics().register(avg=["score"], histogram={"age": [0.0, 10.0, 20.0]})
  bad_scalar = _agent(100)._replace(metrics=ifed.MetricsBundle({"n_sum": 100.0, "score_sum": 100.0}, {}))
  bad_histogram = _agent(100, (0.0, 50.0, 100.0))
  bad_params = _agent(100)._replace(params={"w": torch.tensor([float("nan")])})
  agents = [bad_scalar, _agent(2), bad_histogram, _agent(2), bad_params, _agent(2)]
  with pytest.warns(RuntimeWarning, match="skipped 3 of 6") as warnings:
    result = _plan(ifed.FedAvg(), metrics=metrics).aggregate(agents)
  assert len(warnings) == 1
  assert result.params["w"].item() == 2.0
  assert result.metrics.scalars["n"] == 6.0
  with pytest.raises(ValueError, match="skipped 3 of 6.*max_skipped_share=0.4"):
    _plan(ifed.FedAvg(max_skipped_share=0.4), metrics=metrics).aggregate(agents)


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("bad_first", [False, True])
@pytest.mark.parametrize("key", ["age", "before_train_age", "after_epoch_3_age", "after_train_age"])
def test_plan_boundaries_skip_only_the_bad_contribution(strategy, bad_first, key):
  good = _agent(2, key=key)
  bad = _agent(100, (0.0, 50.0, 100.0), key)
  agents = [bad, good] if bad_first else [good, bad]
  bad_index = 0 if bad_first else 1
  plan = _plan(strategy())
  with pytest.warns(RuntimeWarning, match=f"{bad_index}: .*{key}.*different from the plan"):
    result = plan.aggregate(agents)
  assert result.metrics.histograms == {key: [2.0, 4.0]}
  assert result.metrics.histogram_edges == {key: [0.0, 10.0, 20.0]}
  assert result.metrics.scalars == {"n": 2.0, "score": 2.0}
  if result.params is not None:
    assert result.params["w"].item() == 2.0


@pytest.mark.parametrize("edges", [None, [0.0, 1.0], [0.0, 1.0, 1.0],
                                   [0.0, float("nan"), 20.0], [0.0, 10.0, float("inf")]])
def test_missing_or_malformed_edges_skip_the_whole_contribution(edges):
  with pytest.warns(RuntimeWarning, match="histogram.*boundaries"):
    result = _plan(ifed.FedAvg()).aggregate([_agent(100, edges), _agent(2)])
  assert result.params["w"].item() == 2.0
  assert result.metrics.scalars["n"] == 2.0


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
def test_histogram_skips_respect_the_existing_skip_budget(strategy):
  plan = _plan(strategy(max_skipped_share=0.0))
  with pytest.raises(ValueError, match="max_skipped_share=0.0"):
    plan.aggregate([_agent(2), _agent(100, (0.0, 50.0, 100.0))])


def test_declared_boundaries_win_even_when_bad_contributions_are_the_majority():
  plan = _plan(ifed.FedAvg(max_skipped_share=1.0))
  with pytest.warns(RuntimeWarning, match="skipped 2 of 3"):
    result = plan.aggregate([_agent(100, (0.0, 50.0, 100.0)), _agent(2),
                             _agent(100, (0.0, 50.0, 100.0))])
  assert result.params["w"].item() == 2.0


def test_reusing_a_strategy_does_not_overwrite_an_earlier_plans_boundaries():
  strategy = ifed.FedAvg()
  first = _plan(strategy)
  second = _plan(strategy, (0.0, 50.0, 100.0))
  agents = [_agent(2), _agent(100, (0.0, 50.0, 100.0))]
  with pytest.warns(RuntimeWarning):
    assert first.aggregate(agents).params["w"].item() == 2.0
  with pytest.warns(RuntimeWarning):
    assert second.aggregate(agents).params["w"].item() == 100.0
  assert not hasattr(strategy, "_histogram_edges")


@pytest.mark.parametrize("order", list(itertools.permutations(range(3))))
def test_standalone_pooling_skips_a_boundary_outlier_without_reordering_weights(order):
  agents = [_agent(2), _agent(4), _agent(100, (0.0, 50.0, 100.0))]
  agents = [agents[i] for i in order]
  with pytest.warns(RuntimeWarning, match="majority.*histogram boundaries"):
    bundle, weights = ifed.aggregate_metrics([state.metrics for state in agents])
  assert weights == [0.0 if i == 2 else float((i + 1) * 2) for i in order]
  assert bundle.histograms == {"after_train_age": [6.0, 12.0]}
  assert bundle.scalars["n"] == 6.0
  assert bundle.scalars["score"] == pytest.approx(20.0 / 6.0)
  with pytest.warns(RuntimeWarning, match="zero weight"):
    params = ifed.weighted_fedavg([state.params for state in agents], weights)
  assert params["w"].item() == pytest.approx(20.0 / 6.0)


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
def test_strategies_without_a_plan_reference_skip_the_boundary_minority(strategy):
  with pytest.warns(RuntimeWarning, match="majority.*histogram boundaries"):
    result = strategy().aggregate([_agent(100, (0.0, 50.0, 100.0)), _agent(2), _agent(2)],
                                  agent_schema=ifed.AgentSchema(ifed.AgentState))
  assert result.metrics.histograms == {"after_train_age": [4.0, 8.0]}
  assert result.metrics.scalars["n"] == 4.0


def test_without_a_plan_reference_an_even_split_omits_the_ambiguous_histogram():
  with pytest.warns(RuntimeWarning, match="omitted.*after_train_age"):
    bundle, weights = ifed.aggregate_metrics([_agent(2).metrics, _agent(100, (0.0, 50.0, 100.0)).metrics])
  assert bundle.histograms == {}
  assert bundle.histogram_edges == {}
  assert bundle.scalars["n"] == 102.0
  assert weights == [2.0, 100.0]


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd])
@pytest.mark.parametrize("rejection", ["rows", "params"])
def test_later_rejections_leave_ambiguous_histograms_out_of_the_shared_metrics(strategy, rejection):
  invalid = _agent(0 if rejection == "rows" else 100, (0.0, 50.0, 100.0))
  if rejection == "params":
    invalid = invalid._replace(params={"w": torch.tensor([float("nan")])})
  with pytest.warns(RuntimeWarning) as reported:
    result = strategy(max_skipped_share=1.0).aggregate([
      _agent(2), _agent(2), _agent(100, (0.0, 50.0, 100.0)), invalid,
    ], agent_schema=ifed.AgentSchema(ifed.AgentState))
  assert any("omitted" in str(w.message) for w in reported)
  assert result.metrics.histograms == {}
  assert result.metrics.histogram_edges == {}
  assert result.metrics.scalars["n"] == 104.0


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
def test_no_matching_contributions_fails_even_with_unlimited_skips(strategy):
  with pytest.raises(ValueError, match="no agent metrics it can pool"):
    _plan(strategy(max_skipped_share=1.0)).aggregate([_agent(100, (0.0, 50.0, 100.0))])


def test_axis_free_histograms_still_pool():
  bundle, weights = ifed.aggregate_metrics([_agent(2, None).metrics, _agent(4, None).metrics])
  assert bundle.histograms == {"after_train_age": [6.0, 12.0]}
  assert bundle.histogram_edges == {}
  assert weights == [2.0, 4.0]


def test_axis_free_registration_rejects_incoming_boundaries():
  plan = ifed.build_evaluate(net=torch.nn.Linear(1, 2), source=HistogramRows, target="label",
                             evaluate=scores, metrics=ifed.Metrics().register(avg=["score"], histogram=["age"]))
  with pytest.warns(RuntimeWarning, match="different from the plan"):
    result = plan.aggregate([_agent(2, None)._replace(params={}), _agent(100)._replace(params={})])
  assert result.metrics.scalars["n"] == 2.0
  assert result.metrics.histogram_edges == {}


def test_skipped_metrics_cannot_vote_in_the_parameter_schema():
  good = _agent(2)
  bad = _agent(100, (1.0, 1.0, 0.0))
  with pytest.warns(RuntimeWarning, match="boundaries"):
    _, weights = ifed.aggregate_metrics([bad.metrics, good.metrics, bad.metrics])
  with pytest.warns(RuntimeWarning, match="zero weight"):
    params = ifed.weighted_fedavg([{"wrong": torch.ones(3)}, good.params,
                                  {"wrong": torch.ones(3)}], weights)
  assert list(params) == ["w"]
  assert params["w"].item() == 2.0


@pytest.mark.parametrize("invalid", ["scalar", "histogram", "parameter", "undeclared_scalar", "undeclared_histogram"])
def test_compiled_server_callback_keeps_the_agent_schema(tmp_path, invalid):
  metrics = ifed.Metrics().register(avg=["score"], histogram={"age": [0.0, 10.0, 20.0]})
  plan = _plan(ifed.FedAvg(), metrics=metrics)
  compiled = Compiler(output_dir=str(tmp_path / "build")).compile(
    model=plan.model, init_state=plan.init_state, prepare=plan.prepare,
    aggregate=plan.aggregate, finalize=plan.finalize,
  )
  paths = []
  bad = _agent(100)
  bad = {
    "scalar": bad._replace(metrics=bad.metrics._replace(scalars={"n_sum": 100.0, "score_sum": 100.0})),
    "histogram": _agent(100, (0.0, 50.0, 100.0)),
    "parameter": bad._replace(params={"wrong": torch.ones(2)}),
    "undeclared_scalar": bad._replace(metrics=bad.metrics._replace(
      scalars={**bad.metrics.scalars, "injected_sum": 1.0})),
    "undeclared_histogram": bad._replace(metrics=bad.metrics._replace(
      histograms={**bad.metrics.histograms, "injected": [1.0]})),
  }[invalid]
  for index, state in enumerate([bad, _agent(2)]):
    path = str(tmp_path / f"agent-{index}.state")
    write_blob(path, IFED_MAGIC, torch._C._pickle_save(as_plain_tuples(state)))
    paths.append(path)
  result_path = str(tmp_path / "result.state")
  abi = ServerAbi(str(tmp_path / "build/server/callbacks.pkl"))
  adapter = abi.phases["aggregate"]
  assert adapter.agent_schema is adapter.callback._ifed_agent_schema
  assert adapter.agent_schema.params == plan.agent_schema.params
  assert adapter.agent_schema.metrics == plan.agent_schema.metrics
  with pytest.warns(RuntimeWarning, match="not declared in the plan" if invalid.startswith("undeclared") else "different from the plan"):
    abi.aggregate(paths, result_path)
  result = load_state(result_path, ifed.AggrState)
  assert result.params["w"].item() == 2.0
  assert result.metrics.histogram_edges == {"after_train_age": [0.0, 10.0, 20.0]}


def test_binary_metrics_uses_its_declared_auc_bins():
  plan = ifed.build_evaluate(net=torch.nn.Linear(1, 1), source=HistogramRows, target="label",
                             evaluate=scores, metrics=ifed.BinaryMetrics(auc_bins=2).register(avg=["score"]))
  good = _agent(2, (0.0, 0.5, 1.0), "after_train_roc_pos")._replace(params={})
  bad = _agent(100, (0.0, 50.0, 100.0), "after_train_roc_pos")._replace(params={})
  with pytest.warns(RuntimeWarning, match="roc_pos.*different from the plan"):
    result = plan.aggregate([bad, good])
  assert result.metrics.histograms == {"after_train_roc_pos": [2.0, 4.0]}


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd])
def test_training_schema_contains_only_exported_parameters(strategy):
  net = ContributionNet()
  net.register_parameter("frozen", torch.nn.Parameter(torch.ones(2), requires_grad=False))
  net.register_buffer("buffer", torch.ones(3))
  net.add_module("nested", torch.nn.Linear(2, 3, bias=False).double())
  plan = ifed.build_train(net=net, source=HistogramRows, target="label",
                          loss=ifed.Loss.cross_entropy, strategy=strategy())
  assert plan.agent_schema.params == {
    "w": ((1,), torch.float32), "nested.weight": ((3, 2), torch.float64),
  }
  assert plan.agent_schema.metrics == {"n": "sum", "loss": "avg"}


def test_evaluation_schema_expects_no_parameters():
  plan = ifed.build_evaluate(net=ContributionNet(), source=HistogramRows, target="label",
                             evaluate=scores, metrics=ifed.Metrics().register(avg=["score"]))
  assert plan.agent_schema.params == {}
  assert plan.agent_schema.metrics == {"score": "avg"}
  good = _agent(2)._replace(params={}, metrics=ifed.MetricsBundle(
    {"n_sum": 2.0, "score_avg": 2.0}, {}, avg_weights={"score_avg": 2.0}))
  with pytest.warns(RuntimeWarning, match="parameter names different from the plan"):
    result = plan.aggregate([_agent(100), good])
  assert result.metrics.scalars["n"] == 2.0


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("params", [
  None, {}, {"other": torch.ones(1)}, {"w": torch.ones(2)}, {"w": torch.ones(1).double()},
])
def test_parameter_schema_wins_over_bad_majority(strategy, params):
  plan = _plan(strategy(max_skipped_share=0.75))
  bad = _agent(100)._replace(params=params)
  with pytest.warns(RuntimeWarning, match="skipped 2 of 3.*different from the plan"):
    result = plan.aggregate([bad, _agent(2), bad])
  assert result.metrics.scalars["n"] == 2.0
  if result.params is not None:
    assert result.params["w"].item() == 2.0


def test_parameter_schema_and_metric_rejections_share_one_budget():
  bad_params = _agent(100)._replace(params={"wrong": torch.ones(1)})
  bad_metrics = _agent(100, (0.0, 50.0, 100.0))
  agents = [bad_params, _agent(2), bad_metrics, _agent(2)]
  with pytest.warns(RuntimeWarning, match="skipped 2 of 4") as warnings:
    result = _plan(ifed.FedAvg(max_skipped_share=0.5)).aggregate(agents)
  assert len(warnings) == 1
  assert "0:" in str(warnings[0].message) and "2:" in str(warnings[0].message)
  assert result.metrics.scalars["n"] == 4.0
  assert result.params["w"].item() == 2.0
  with pytest.raises(ValueError, match="skipped 2 of 4.*max_skipped_share=0.25"):
    _plan(ifed.FedAvg(max_skipped_share=0.25)).aggregate(agents)


def test_plan_parameter_constraints_apply_before_weight_outlier_detection():
  agents = [_agent(1), _agent(1), _agent(10_000_000)]
  agents += [_agent(10_000)._replace(params={"other": torch.ones(2)}) for _ in range(2)]
  with pytest.warns(RuntimeWarning, match="skipped 3 of 5"):
    result = _plan(ifed.FedAvg(max_skipped_share=0.6)).aggregate(agents)
  assert result.metrics.scalars["n"] == 2.0
  assert result.params["w"].item() == 1.0


@pytest.mark.parametrize("kind", ["scalar", "histogram"])
@pytest.mark.parametrize("name", ["n", "loss"])
@pytest.mark.parametrize("prefix", ["", "after_train_"])
def test_training_metrics_are_validated_at_every_stage(kind, name, prefix):
  plan = _plan(ifed.FedAvg())
  good = _agent(2)._replace(metrics=ifed.MetricsBundle(
    {"n_sum": 2.0, "loss_avg": 3.0, "after_train_n_sum": 2.0, "after_train_loss_avg": 4.0}, {},
  ))
  scalars = dict(good.metrics.scalars)
  del scalars[prefix + name + ("_sum" if name == "n" else "_avg")]
  if kind == "scalar":
    scalars[prefix + name + ("_avg" if name == "n" else "_sum")] = 100.0
  histograms = {prefix + name: [100.0]} if kind == "histogram" else {}
  bad = _agent(100)._replace(metrics=ifed.MetricsBundle(scalars, histograms))
  with pytest.warns(RuntimeWarning, match="declared scalar|different from the plan"):
    result = plan.aggregate([bad, good])
  assert result.params["w"].item() == 2.0
  assert result.metrics.scalars == {"n": 2.0, "loss": 3.0, "after_train_n": 2.0, "after_train_loss": 4.0}


def _model_with_training_totals(plan, monkeypatch):
  model = plan.model()
  model.seen.fill_(10.0)
  model.rows.fill_(6.0)
  model.loss_sum.fill_(18.0)
  monkeypatch.setitem(model.dump.__func__.__globals__, "dump_params",
                      lambda: {"net.w": torch.ones(1)})
  return model


def test_dump_collects_training_and_evaluation_from_one_accumulator(monkeypatch):
  metrics = ifed.Metrics().register(sum=["total_loss"], avg=["score"], histogram={"age": [0.0, 10.0, 20.0]})
  plan = _plan(ifed.FedAvg(), metrics=metrics)
  model = _model_with_training_totals(plan, monkeypatch)
  ctx = ifed.EvalContext(4)
  model.metrics.track("total_loss", 4.0, ctx)
  model.metrics.track("score", 0.5, ctx, 2.0)
  model.metrics.track("age", [1.0, 2.0], ctx)
  state = model.dump()
  assert state.metrics.scalars == {
    "n_sum": 10.0, "loss_avg": 3.0, "after_train_total_loss_sum": 4.0, "after_train_score_avg": 0.5,
  }
  assert state.metrics.avg_weights == {"loss_avg": 6.0, "after_train_score_avg": 2.0}
  assert state.metrics.histograms == {"after_train_age": [1.0, 2.0]}
  assert state.metrics.histogram_edges == {"after_train_age": [0.0, 10.0, 20.0]}
  assert model.metrics.collect() == state.metrics
  assert plan.aggregate([state]).metrics.scalars["loss"] == 3.0


@pytest.mark.parametrize("kwargs,name", [
  ({"sum": ["loss"]}, "loss"),
  ({"avg": ["loss"], "weighted": False}, "loss"),
  ({"histogram": ["loss"]}, "loss"),
  ({"avg": ["n"]}, "n"),
  ({"histogram": ["n"]}, "n"),
])
def test_conflicting_training_metric_declarations_fail_at_build_time(kwargs, name):
  metrics = ifed.Metrics().register(**kwargs)
  before = metrics.metric_schema()
  with pytest.raises(ValueError, match=f"Training requires metric '{name}'"):
    _plan(ifed.FedAvg(), metrics=metrics)
  assert metrics.metric_schema() == before


def test_matching_training_declarations_use_the_same_registry(monkeypatch):
  metrics = ifed.Metrics().register(sum=["n"], avg=["loss"])
  plan = _plan(ifed.FedAvg(), metrics=metrics)
  model = _model_with_training_totals(plan, monkeypatch)
  assert model.metrics is metrics
  assert plan.agent_schema.metrics == metrics.metric_schema()
  assert model.dump().metrics.scalars == {"n_sum": 10.0, "loss_avg": 3.0}


@pytest.mark.parametrize("metrics", [ifed.BinaryMetrics(), ifed.MulticlassMetrics(2), ifed.RegressionMetrics()])
def test_training_reuses_builtin_n_without_allowing_evaluation_to_overwrite_it(metrics, monkeypatch):
  plan = _plan(ifed.FedAvg(), metrics=metrics)
  model = _model_with_training_totals(plan, monkeypatch)
  assert model.dump().metrics.scalars["n_sum"] == 10.0
  assert plan.agent_schema.metrics["n"] == "sum"
  with pytest.raises(ValueError, match="reserved"):
    model.metrics.track("n", 1.0, ifed.EvalContext(4))


def test_dump_cannot_record_an_unregistered_training_metric(monkeypatch):
  model = _model_with_training_totals(_plan(ifed.FedAvg()), monkeypatch)
  del model.metrics._reduce["loss"]
  with pytest.raises(ValueError, match="metric 'loss' is not registered"):
    model.dump()
