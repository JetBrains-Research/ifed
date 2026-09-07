"""The one directory a plan compiles in: what ``init()`` and the model's ``__init__`` read from."""

import os
from typing import Dict, NamedTuple, Optional

import pytest
import torch

from ifed.compiler import compile_plan, load
from ifed.phases import load_state

PLAN = '''
# {tag}
from pathlib import Path
from typing import Dict, NamedTuple, Optional

import torch
import torch.nn as nn

from ifed import Dataset, FederatedModel, Float, Flow, Optimizer, dump_params, load_params


class Xs(Dataset):
  x = Float()
  y = Float()


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class ServerState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class Tiny(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1)), batch_size=1)
    Path("seed.txt").read_text()  # raises unless the build stands where the plan reads from
    self.fc = nn.Linear(1, 1)

  def source(self, data: Xs) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc(data["x"].unsqueeze(1)).squeeze(-1)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output, data["y"])

  def load(self, state: AgentState) -> None:
    load_params(state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params())


{init}
  seed = float(Path("seed.txt").read_text())
  return ServerState(params={{"seed": torch.tensor([seed])}})


def prepare(server_state: ServerState):
  return AgentState(params=server_state.params), ServerState(params=server_state.params)


def aggregate(states: list[AgentState]) -> AgentState:
  return states[0]


def finalize(aggr: AgentState, inter: ServerState) -> ServerState:
  return ServerState(params=aggr.params)
'''


class ServerState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


def _plan_dir(tmp_path, tag, seed=None, init="def init() -> ServerState:"):
  # the tag keeps each plan's content unique: the module name is a content hash, and two
  # plans sharing it would claim one TorchScript qualified name
  d = tmp_path / "task"
  d.mkdir()
  (d / "plan.py").write_text(PLAN.format(tag=tag, init=init))
  if seed is not None:
    (d / "seed.txt").write_text(seed)
  return d


def _input_dir(tmp_path, seed):
  d = tmp_path / "input"
  d.mkdir()
  (d / "seed.txt").write_text(seed)
  return d


def _seed_of(result) -> float:
  return load_state(result.init_state, ServerState).params["seed"].item()


def test_a_plan_stands_in_its_own_directory_without_an_input_dir(tmp_path):
  plan_dir = _plan_dir(tmp_path, "own-dir", seed="1")
  result = compile_plan(str(plan_dir), output_dir=str(tmp_path / "out"))
  assert _seed_of(result) == 1.0


def test_an_input_dir_is_where_both_init_and_the_model_stand(tmp_path):
  # the seed lives only in the input directory, so standing in the plan directory fails
  plan_dir = _plan_dir(tmp_path, "input-only")
  result = compile_plan(
    str(plan_dir),
    output_dir=str(tmp_path / "out"),
    input_dir=str(_input_dir(tmp_path, "42")),
  )
  assert _seed_of(result) == 42.0


def test_an_input_dir_wins_over_the_plan_directory(tmp_path):
  plan_dir = _plan_dir(tmp_path, "both", seed="1")
  result = compile_plan(
    str(plan_dir),
    output_dir=str(tmp_path / "out"),
    input_dir=str(_input_dir(tmp_path, "42")),
  )
  assert _seed_of(result) == 42.0


def test_compiling_with_an_input_dir_leaves_the_working_directory_alone(tmp_path):
  plan_dir = _plan_dir(tmp_path, "restore", seed="1")
  before = os.getcwd()
  compile_plan(
    str(plan_dir),
    output_dir=str(tmp_path / "out"),
    input_dir=str(_input_dir(tmp_path, "42")),
  )
  assert os.getcwd() == before


def test_an_init_that_takes_an_argument_is_refused(tmp_path):
  plan_dir = _plan_dir(tmp_path, "stale", seed="1", init="def init(input_dir) -> ServerState:")
  with pytest.raises(ValueError, match=r"init\(\) is called with no arguments"):
    load(str(plan_dir))


def test_an_init_whose_argument_has_a_default_is_left_alone(tmp_path):
  plan_dir = _plan_dir(tmp_path, "defaulted", seed="1",
                       init="def init(input_dir=None) -> ServerState:")
  result = compile_plan(str(plan_dir), output_dir=str(tmp_path / "out"))
  assert _seed_of(result) == 1.0
