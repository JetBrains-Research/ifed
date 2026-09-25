from typing import NamedTuple

import pytest
import torch

import ifed
from ifed._adapters import Aggregate
from ifed._wire import IFED_MAGIC, write_blob


class Output(NamedTuple):
  value: float


class Input(NamedTuple):
  count: int


class Handwritten:
  def load(self, state: Input):
    pass

  def dump(self) -> Output:
    raise AssertionError("Schema inference must not execute dump()")


def aggregate(states: list[Output], *, agent_schema):
  return agent_schema


def plan(**overrides):
  kwargs = dict(model=Handwritten, init=lambda: None, prepare=lambda state: None,
                aggregate=aggregate, finalize=lambda aggr, inter: None)
  return ifed.Plan(**{**kwargs, **overrides})


def test_handwritten_schema_uses_output_type_without_guessing_constraints():
  task = plan()
  assert task.agent_schema == ifed.AgentSchema(Output)
  assert task.agent_schema.params is None
  assert task.aggregate([]) is task.agent_schema
  assert Aggregate(task.aggregate).agent_schema is task.agent_schema


def test_explicit_schema_is_shared_by_plan_callback_and_adapter():
  schema = ifed.AgentSchema(Output, params={}, metrics={"score": "avg"})
  task = plan(agent_schema=schema)
  assert task.agent_schema is schema
  assert task.aggregate([]) is schema
  assert Aggregate(task.aggregate).agent_schema is schema


def test_explicit_schema_cannot_replace_an_already_bound_schema():
  task = plan()
  with pytest.raises(ValueError, match="already bound to a different AgentSchema"):
    plan(aggregate=task.aggregate, agent_schema=ifed.AgentSchema(Output, params={}))


@pytest.mark.parametrize("mismatch", ["dump", "aggregate", "schema"])
def test_state_type_disagreement_fails_when_building_plan(mismatch):
  class WrongModel:
    def dump(self) -> Input:
      pass

  def wrong_aggregate(states: list[Input]):
    pass

  overrides = {
    "dump": {"model": WrongModel},
    "aggregate": {"aggregate": wrong_aggregate},
    "schema": {"agent_schema": ifed.AgentSchema(Input)},
  }
  with pytest.raises(ValueError, match="Agent state types disagree"):
    plan(**overrides[mismatch])


def test_unannotated_callback_inherits_dump_output_type(tmp_path):
  received = []

  def callback(states):
    received.extend(states)
    return states[0]

  task = plan(aggregate=callback)
  adapter = Aggregate(task.aggregate)
  source = str(tmp_path / "agent.state")
  paths = {"agent_state_paths": [source], "aggr_state_path": str(tmp_path / "result.state")}
  write_blob(source, IFED_MAGIC, torch._C._pickle_save(("bad",)))
  with pytest.raises(ValueError, match="Output.value: expected float, got str"):
    adapter.run(str(tmp_path), paths)
  assert received == []
  write_blob(source, IFED_MAGIC, torch._C._pickle_save((2,)))
  adapter.run(str(tmp_path), paths)
  assert received == [Output(2.0)]
  assert type(received[0].value) is float


def test_schema_detaches_mutable_declarations():
  params = {"weight": ((2,), torch.float32)}
  metrics = {"score": "avg"}
  schema = ifed.AgentSchema(ifed.AgentState, params=params, metrics=metrics)
  params.clear()
  metrics.clear()
  assert schema.params == {"weight": ((2,), torch.float32)}
  assert schema.metrics == {"score": "avg"}


@pytest.mark.parametrize("params", [None, {}])
def test_unknown_parameter_constraints_differ_from_no_parameters(params):
  strategy = ifed.MetricAgg()
  good = ifed.AgentState(params={}, metrics=ifed.MetricsBundle({"n_sum": 1.0}, {}))
  unexpected = good._replace(params={"w": torch.ones(1)})
  schema = ifed.AgentSchema(ifed.AgentState, params=params)
  if params is None:
    assert strategy.aggregate([good, unexpected], agent_schema=schema).metrics.scalars == {"n": 2.0}
  else:
    with pytest.warns(RuntimeWarning, match="parameter names different from the plan"):
      assert strategy.aggregate([good, unexpected], agent_schema=schema).metrics.scalars == {"n": 1.0}


def test_binding_keeps_callback_available_for_import_validation():
  from ifed._serverplan import _reject_call_time_imports

  def bad_aggregate(states: list[Output]):
    import ifed.server
    return states[0]

  task = plan(aggregate=bad_aggregate)
  with pytest.raises(ValueError, match="inside the function body"):
    _reject_call_time_imports(task.aggregate)
