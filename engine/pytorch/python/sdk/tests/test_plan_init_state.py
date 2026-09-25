"""plan.init_state: init() run once, and the weights round one starts from filled in."""

import os
from pathlib import Path
from typing import Dict

import pytest
import torch
import torch.nn as nn

import ifed
from ifed import Dataset, FedAvg, FedSgd, Float, Integer, Loss, MetricsBundle, ServerState


def _repo_root() -> Path:
  for parent in Path(__file__).resolve().parents:
    if (parent / ".git").exists():
      return parent
  raise RuntimeError("could not locate repo root above " + __file__)


IRIS_PATH = str(_repo_root() / "examples" / "pytorch-builder" / "iris.parquet")
IRIS = ifed.ParquetDataset("Iris", path=IRIS_PATH)
_EMPTY = MetricsBundle(scalars={}, histograms={})


class Iris(Dataset):
  sepal_length = Float(); sepal_width = Float()
  petal_length = Float(); petal_width = Float(); species = Integer()


class MyNet(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(42)
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))



def source(data: Iris) -> Dict[str, torch.Tensor]:
  out = data.tensors()
  out["x"] = torch.stack([
    out["sepal_length"], out["sepal_width"], out["petal_length"], out["petal_width"],
  ], dim=1)
  return out

def _plan(**kwargs):
  kwargs.setdefault("net", MyNet())
  kwargs.setdefault("source", source)
  kwargs.setdefault("target", "species")
  kwargs.setdefault("loss", Loss.cross_entropy)
  kwargs.setdefault("batch_size", None)
  kwargs.setdefault("shuffle", False)
  return ifed.build_train(**kwargs)


def _trainable(net) -> Dict[str, torch.Tensor]:
  return {name: value for name, value in net.named_parameters() if value.requires_grad}


def _counted(plan):
  """The same plan with its init() counted, so a read and a submit can be told apart."""
  calls = []

  def init():
    calls.append(os.getcwd())
    return plan.init()

  return ifed.Plan(
    model=plan.model, init=init, prepare=plan.prepare,
    aggregate=plan.aggregate, finalize=plan.finalize,
  ), calls


# --- a state carrying no weights of its own ---

def test_fedavg_carries_no_weights_and_init_state_fills_the_baked_ones():
  net = MyNet()
  plan = _plan(net=net, strategy=FedAvg())
  # what the task uploads: params=None still means "the weights model.pt already carries"
  assert plan._initial.params is None
  filled = plan.init_state.params
  assert sorted(filled) == sorted(_trainable(net))
  for name, value in _trainable(net).items():
    assert torch.equal(filled[name], value)


def test_the_rest_of_the_state_is_left_as_the_plan_wrote_it():
  plan = _plan(strategy=FedAvg())
  raw, filled = plan._initial, plan.init_state
  assert type(filled) is type(raw)
  assert (filled.round, filled.metrics) == (raw.round, raw.metrics)


def test_the_filled_weights_are_a_copy_the_net_cannot_feel():
  net = MyNet()
  plan = _plan(net=net, strategy=FedAvg())
  before = {name: value.clone() for name, value in _trainable(net).items()}
  for value in plan.init_state.params.values():
    value.add_(1.0)
  for name, value in before.items():
    assert torch.equal(value, _trainable(net)[name])
  # and the state the task uploads carries no weights to poison
  assert plan._initial.params is None


def test_weights_the_net_freezes_are_left_out_as_the_wire_leaves_them_out():
  net = MyNet()
  net.fc1.bias.requires_grad_(False)
  plan = _plan(net=net, strategy=FedAvg())
  assert "fc1.bias" not in plan.init_state.params
  assert "fc1.weight" in plan.init_state.params


def test_scoring_the_filled_weights_matches_scoring_the_same_net_seeded_by_hand():
  net = MyNet()
  filled = _plan(net=net, strategy=FedAvg())
  seeded = _plan(net=MyNet(), strategy=FedSgd())
  assert filled.loss(filled.init_state.params, IRIS) == pytest.approx(
    seeded.loss(seeded.init_state.params, IRIS), rel=1e-9)


def test_a_hand_written_plan_gets_the_state_its_init_returned():
  init = lambda: ServerState(params=None, round=0, metrics=_EMPTY)
  plan = ifed.Plan(
    model=type("Model", (), {}), init=init,
    prepare=lambda s: None, aggregate=lambda s: None, finalize=lambda a, i: None,
  )
  # no net= to read the weights off, so there is nothing to fill in
  assert plan.init_state is plan._initial
  assert plan.init_state.params is None


# --- weights the plan did set ---

def test_fedsgd_keeps_the_seed_it_carries():
  seed = {name: value.detach().clone() + 1.0 for name, value in _trainable(MyNet()).items()}
  plan = _plan(strategy=FedSgd(seed))
  assert sorted(plan.init_state.params) == sorted(seed)
  for name, value in seed.items():
    assert torch.equal(plan.init_state.params[name], value)


def test_the_seed_it_carries_is_handed_out_as_a_copy():
  seed = {name: value.detach().clone() for name, value in _trainable(MyNet()).items()}
  plan = _plan(strategy=FedSgd(seed))
  for value in plan.init_state.params.values():
    value.add_(1.0)
  for name, value in _trainable(MyNet()).items():
    assert torch.equal(seed[name], value)


# --- run once ---

def test_init_runs_once_however_often_the_state_is_read():
  plan, calls = _counted(_plan(strategy=FedAvg()))
  first = plan.init_state
  assert plan.init_state is first
  assert plan._initial is plan._initial
  assert len(calls) == 1


def test_the_submitted_state_is_the_one_the_plan_already_ran(tmp_path):
  from ifed.phases import load_state
  from ifed.remote import _client

  plan, calls = _counted(_plan(strategy=FedAvg()))
  plan.loss(plan.init_state.params, IRIS)
  result = _client._compile(plan, str(tmp_path))
  assert len(calls) == 1
  # the artifact carries the state as the plan wrote it, weights and all
  assert load_state(result.init_state, ServerState).params is None


def test_a_local_run_starts_from_the_weights_the_plan_reported():
  """The payoff: an init drawing fresh weights every call is drawn once, and the round the
  plan runs is the round plan.loss scored -- the same full batch at the same seed weights."""
  built = _plan(strategy=FedSgd())
  draws = []

  def init():
    state = built.init()
    draws.append(None)
    return state._replace(
      params={name: torch.randn_like(value) for name, value in state.params.items()})

  plan = ifed.Plan(
    model=built.model, init=init, prepare=built.prepare,
    aggregate=built.aggregate, finalize=built.finalize,
  )
  reported = plan.init_state.params
  with ifed.submit(plan, ifed.LocalDatastore(datasets=[IRIS]), iterations=1) as task:
    task.wait()
    state = task.result()
  assert len(draws) == 1
  assert plan.loss(reported, IRIS) == pytest.approx(state.metrics.scalars["loss"], rel=1e-6)
