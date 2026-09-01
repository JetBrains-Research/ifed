"""Run: a compiled plan stepped one iteration at a time, which is what a session does locally."""

import importlib.util
import pathlib
import sys

import pytest
import torch

FIXTURE = pathlib.Path(__file__).parent / "fixtures" / "frozen_params" / "plan.py"


class _Plan:
  def __init__(self, module):
    self.model = module.Model
    self.init = module.init
    self.prepare = module.prepare
    self.aggregate = module.aggregate
    self.finalize = module.finalize
    self.export = None


@pytest.fixture(scope="module")
def run(tmp_path_factory):
  from ifed.player import run_plan

  spec = importlib.util.spec_from_file_location("player_run_plan", str(FIXTURE))
  module = importlib.util.module_from_spec(spec)
  sys.modules["player_run_plan"] = module
  spec.loader.exec_module(module)
  rows = [{"x": torch.randn(1).squeeze(), "y": torch.randint(0, 2, (1,)).squeeze()}
          for _ in range(8)]
  try:
    yield run_plan(_Plan(module), agents=[{"Xs": rows}],
                   work_dir=str(tmp_path_factory.mktemp("player-run")))
  finally:
    sys.modules.pop("player_run_plan", None)


def test_a_fresh_run_has_run_no_iteration(run):
  assert run.iteration == 0


def test_the_initial_state_is_the_compiled_one(run):
  assert run.state().params is None


def test_each_step_advances_the_iteration_and_returns_trained_params(run):
  first = run.step()
  assert run.iteration == 1
  assert "trainable.weight" in first.params

  second = run.step()
  assert run.iteration == 2
  assert not torch.allclose(first.params["trainable.weight"], second.params["trainable.weight"])


def test_seed_makes_the_next_step_continue_from_a_state_built_here(run):
  run.seed(run.state()._replace(params=None))
  assert run.state().params is None
  stepped = run.step()
  assert "trainable.weight" in stepped.params


def test_agents_is_a_count_on_its_own_and_the_data_itself_as_a_list():
  from ifed.player import _agent_specs

  assert _agent_specs(None) == [{}]
  assert _agent_specs(3) == [{}, {}, {}]
  assert _agent_specs([{"Xs": [{"x": 1.0}]}]) == [{"Xs": [{"x": 1.0}]}]
  assert _agent_specs([{"Xs": "a.parquet"}, {"Xs": "b.parquet"}]) == [
    {"Xs": "a.parquet"}, {"Xs": "b.parquet"},
  ]


def test_agents_refuses_a_shape_that_is_neither_a_count_nor_one_dict_per_agent():
  from ifed.player import _agent_specs

  with pytest.raises(TypeError, match="agents="):
    _agent_specs({"Xs": [{"x": 1.0}]})
  with pytest.raises(TypeError, match=r"agents\[1\]"):
    _agent_specs([{"Xs": []}, "b.parquet"])


def test_a_wrong_agents_shape_is_refused_before_the_plan_compiles(tmp_path):
  from ifed.player import Run

  def never_compiled(work_dir):
    raise AssertionError("the agents are read before compiling")

  with pytest.raises(TypeError, match="agents="):
    Run(never_compiled, agents="iris.parquet", work_dir=str(tmp_path))
