import numpy as np
import pytest
import torch

import ifed
from ifed._adapters import Aggregate, _load_state
from ifed._serverplan import dump
from ifed._wire import IFED_MAGIC, write_blob
from ifed.agent_schema import _bind_agent_schema
from ifed_server_abi import ServerAbi


def bundle():
  return ifed.MetricsBundle(
    {"n_sum": 10.0, "score_avg": 0.75}, {"bins": [2.0, 8.0]},
    histogram_edges={"bins": [0.0, 0.5, 1.0]}, avg_weights={"score_avg": 10.0},
  )


def malformed(section, value):
  good = bundle()
  fields = {
    "rows": {"scalars": {**good.scalars, "n_sum": value}},
    "scalar": {"scalars": {**good.scalars, "score_avg": value}},
    "weight": {"avg_weights": {"score_avg": value}},
    "histogram": {"histograms": {"bins": [2.0, value]}},
    "boundaries": {"histogram_edges": {"bins": [0.0, value, 1.0]}},
  }
  return good._replace(**fields[section])


@pytest.mark.parametrize("section", ["rows", "scalar", "weight", "histogram", "boundaries"])
@pytest.mark.parametrize("value", [None, "abc", "2", [], {}, True, 10 ** 400],
                         ids=["null", "text", "numeric-text", "list", "dict", "bool", "overflow"])
@pytest.mark.parametrize("bad_index", [0, 1])
def test_malformed_metrics_skip_the_whole_bundle_without_coercion(section, value, bad_index):
  bundles = [bundle(), bundle()]
  bundles[bad_index] = malformed(section, value)
  with pytest.warns(RuntimeWarning, match=rf"{bad_index}: .*non-numeric") as reported:
    result, weights = ifed.aggregate_metrics(bundles)
  assert len(reported) == 1
  assert result.scalars == {"n": 10.0, "score": 0.75}
  assert result.histograms == {"bins": [2.0, 8.0]}
  assert weights == [0.0 if i == bad_index else 10.0 for i in range(2)]


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("section", ["rows", "scalar", "weight", "histogram", "boundaries"])
def test_malformed_metrics_cannot_contribute_parameters_and_respect_skip_budget(strategy, section):
  agents = [
    ifed.AgentState({"w": torch.tensor([2.0])}, bundle()),
    ifed.AgentState({"w": torch.tensor([999.0])}, malformed(section, "abc")),
  ]
  schema = ifed.AgentSchema(ifed.AgentState)
  with pytest.warns(RuntimeWarning, match="1: .*non-numeric") as reported:
    result = strategy().aggregate(agents, agent_schema=schema)
  assert len(reported) == 1
  assert result.metrics.scalars == {"n": 10.0, "score": 0.75}
  assert result.metrics.histograms == {"bins": [2.0, 8.0]}
  if result.params is not None:
    assert result.params["w"].item() == 2.0
  with pytest.raises(ValueError, match="skipped 1 of 2.*max_skipped_share=0.0.*non-numeric"):
    strategy(max_skipped_share=0.0).aggregate(agents, agent_schema=schema)
  with pytest.raises(ValueError, match="no agent metrics.*non-numeric"):
    strategy().aggregate([agents[1]], agent_schema=schema)


@pytest.mark.parametrize("field,value", [
  ("scalars", None), ("histograms", []), ("avg_weights", []), ("histogram_edges", []),
  ("scalars", {1: 2.0}), ("histograms", {1: [2.0]}),
  ("histograms", {"bins": None}), ("histogram_edges", {"bins": "abc"}),
])
def test_malformed_metric_containers_are_skipped(field, value):
  with pytest.warns(RuntimeWarning, match="1: .*not a"):
    result, weights = ifed.aggregate_metrics([bundle(), bundle()._replace(**{field: value})])
  assert result.scalars == {"n": 10.0, "score": 0.75}
  assert weights == [10.0, 0.0]


def test_native_and_numpy_real_numbers_remain_usable():
  valid = bundle()._replace(scalars={"n_sum": 10, "score_avg": np.float32(0.75)})
  result, weights = ifed.aggregate_metrics([valid])
  assert result.scalars == {"n": 10.0, "score": 0.75}
  assert weights == [10.0]


@pytest.mark.parametrize("strategy", [ifed.FedAvg, ifed.FedSgd, ifed.MetricAgg])
@pytest.mark.parametrize("section", ["rows", "scalar", "weight", "histogram", "boundaries"])
def test_invalid_metrics_on_the_wire_are_skipped_with_their_parameters(strategy, section, tmp_path):
  schema = ifed.AgentSchema(ifed.AgentState, params={"w": ((1,), torch.float32)})
  agents = [
    ifed.AgentState({"w": torch.tensor([2.0])}, bundle()),
    ifed.AgentState({"w": torch.tensor([999.0])}, malformed(section, "abc")),
  ]
  paths = {"agent_state_paths": [], "aggr_state_path": str(tmp_path / "result.state")}
  for index, agent in enumerate(agents):
    path = str(tmp_path / f"agent-{index}.state")
    metrics = agent.metrics
    if index == 1:
      if section in ("rows", "scalar"):
        metrics = metrics._replace(scalars={key: "abc" for key in metrics.scalars})
      elif section == "histogram":
        metrics = metrics._replace(histograms={"bins": ["abc", "abc"]})
      elif section == "boundaries":
        metrics = metrics._replace(histogram_edges={"bins": ["abc", "abc", "abc"]})
    write_blob(path, IFED_MAGIC, torch._C._pickle_save((agent.params, tuple(metrics))))
    paths["agent_state_paths"].append(path)
  callback = _bind_agent_schema(strategy().aggregate, schema)
  with pytest.warns(RuntimeWarning, match="1: .*Invalid agent state.*expected float, got str") as reported:
    Aggregate(callback).run(str(tmp_path), paths)
  assert len(reported) == 1
  result = _load_state(paths["aggr_state_path"], ifed.AggrState)
  assert result.metrics.scalars == {"n": 10.0, "score": 0.75}
  if result.params is not None:
    assert result.params["w"].item() == 2.0
  callback = _bind_agent_schema(strategy(max_skipped_share=0.0).aggregate, schema)
  with pytest.raises(ValueError, match="skipped 1 of 2.*max_skipped_share=0.0.*Invalid agent state"):
    Aggregate(callback).run(str(tmp_path), paths)


def test_invalid_metrics_skip_after_serialized_server_bundle_round_trip(tmp_path):
  strategy = ifed.FedAvg()
  schema = ifed.AgentSchema(ifed.AgentState, params={"w": ((1,), torch.float32)})
  bundle_path = str(tmp_path / "callbacks.pkl")
  dump({
    "prepare": strategy.prepare,
    "aggregate": _bind_agent_schema(strategy.aggregate, schema),
    "finalize": strategy.finalize,
  }, bundle_path)
  states = [
    ({"w": torch.tensor([2.0])}, tuple(bundle())),
    ({"w": torch.tensor([999.0])}, tuple(bundle()._replace(
      scalars={"n_sum": "abc", "score_avg": "abc"}))),
  ]
  paths = {"agent_state_paths": [], "aggr_state_path": str(tmp_path / "result.state")}
  for index, state in enumerate(states):
    path = str(tmp_path / f"agent-{index}.state")
    write_blob(path, IFED_MAGIC, torch._C._pickle_save(state))
    paths["agent_state_paths"].append(path)
  with pytest.warns(RuntimeWarning, match="1: .*Invalid agent state.*expected float, got str"):
    ServerAbi(bundle_path).phases["aggregate"].run(str(tmp_path), paths)
  result = _load_state(paths["aggr_state_path"], ifed.AggrState)
  assert result.params["w"].item() == 2.0
  assert result.metrics.scalars == {"n": 10.0, "score": 0.75}
