"""Generated classes stay importable while their owners live and release discarded state."""

import gc
import importlib
import inspect
import linecache
import sys
import weakref
from typing import Dict, List, NamedTuple

import cloudpickle
import pytest
import torch

import ifed
from ifed.compiler import entry
from ifed.compiler.analyze import analyze


class LifetimeRows(ifed.Dataset):
  x = ifed.Float()
  y = ifed.Float()


class Net(torch.nn.Module):
  def forward(self, inputs: torch.Tensor) -> torch.Tensor:
    return inputs


class Source(ifed.Source):
  def forward(self, data: LifetimeRows) -> Dict[str, torch.Tensor]:
    return {"inputs": data.x.tensor().unsqueeze(1), "y": data.y.tensor()}


def loss(output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
  return (output.flatten() - target).square().mean()


def score(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"error": float(loss(output, target))}


class Count(NamedTuple):
  n: int


class Mapper(ifed.Mapper):
  def forward(self, data: LifetimeRows) -> Count:
    return Count(data.len())


def total(states: List[Count]) -> Count:
  return Count(sum(state.n for state in states))


def build(flow):
  if flow == "collect":
    state = Mapper()
    plan = ifed.build_collect(map=state, reduce=total)
  else:
    state = Source()
    args = dict(net=Net(), source=state, target="y")
    if flow == "train":
      plan = ifed.build_train(**args, loss=loss)
    else:
      plan = ifed.build_evaluate(
        **args, evaluate=score, metrics=ifed.Metrics().register(avg=["error"]),
      )
  return plan, weakref.ref(state)


@pytest.mark.parametrize("flow", ["train", "evaluate", "collect"])
@pytest.mark.parametrize("owner", ["plan", "class", "instance", "entry"])
def test_discarded_builder_releases_state_and_generated_modules(flow, owner):
  plan, state_ref = build(flow)
  model_ref = weakref.ref(plan.model)
  names = [plan.model.__module__]
  origin = None
  if owner == "plan":
    held = plan
  elif owner == "class":
    held = plan.model
  elif owner == "instance":
    held = plan.model()
  else:
    held = entry.build(plan.model, analyze(plan.model))
    names.append(type(held).__module__)
    origin = sys.modules[names[-1]].__file__
    assert "class Entry(" in inspect.getsource(type(held))
  del plan
  gc.collect()

  assert state_ref() is not None
  assert importlib.import_module(names[0]).__dict__["__name__"] == names[0]
  assert getattr(sys.modules[names[0]], model_ref().__name__) is model_ref()
  assert cloudpickle.loads(cloudpickle.dumps(model_ref())) is model_ref()

  del held
  gc.collect()
  assert state_ref() is None
  assert model_ref() is None
  assert all(name not in sys.modules for name in names)
  if origin is not None:
    assert origin not in linecache.cache


def test_discarded_local_loss_releases_its_cached_model_and_source_copies():
  plan, source_ref = build("train")
  data = LifetimeRows.from_rows([{"x": 1.0, "y": 1.0}])
  assert plan.loss({}, data) == 0.0
  spec = plan.model._ifed_local
  references = [weakref.ref(value) for value in (
    plan.model, spec.model, spec.model.net, spec.model.src, spec.source_template,
  )]
  del spec, plan
  gc.collect()
  assert source_ref() is None
  assert all(reference() is None for reference in references)


def test_entry_is_cached_while_live_and_can_be_rebuilt_after_collection():
  plan, _ = build("train")
  first = entry.build(plan.model, analyze(plan.model))
  second = entry.build(plan.model, analyze(plan.model))
  assert type(first) is type(second)
  reference = weakref.ref(type(first))
  name = type(first).__module__
  del first, second
  gc.collect()
  assert reference() is None
  assert name not in sys.modules

  rebuilt = entry.build(plan.model, analyze(plan.model))
  assert type(rebuilt).__module__ == name
  assert "class Entry(" in inspect.getsource(type(rebuilt))
