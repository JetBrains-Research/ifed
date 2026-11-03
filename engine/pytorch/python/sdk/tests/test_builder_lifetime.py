"""Anonymous generated classes retain live state and release it with their owners."""

import gc
import inspect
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
def test_discarded_builder_releases_state_and_generated_classes(flow, owner):
  plan, state_ref = build(flow)
  model_ref = weakref.ref(plan.model)
  if owner == "plan":
    held = plan
  elif owner == "class":
    held = plan.model
  elif owner == "instance":
    held = plan.model()
  else:
    held = entry.build(plan.model, analyze(plan.model))
    assert "def source_entry(" in inspect.getsource(type(held).source_entry)
  del plan
  gc.collect()

  assert state_ref() is not None
  assert getattr(sys.modules[model_ref().__module__], model_ref().__name__, None) is not model_ref()
  assert cloudpickle.loads(cloudpickle.dumps(model_ref())) is model_ref()

  del held
  gc.collect()
  assert state_ref() is None
  assert model_ref() is None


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
  source_entry = type(first).source_entry
  del first, second
  gc.collect()
  assert reference() is None

  rebuilt = entry.build(plan.model, analyze(plan.model))
  assert type(rebuilt).source_entry is source_entry
  assert "def source_entry(" in inspect.getsource(source_entry)


@pytest.mark.parametrize("flow", ["train", "evaluate", "collect"])
def test_builds_share_adapters_without_sharing_model_classes_or_state(flow):
  first, first_state = build(flow)
  second, second_state = build(flow)
  first_entry = entry.build(first.model, analyze(first.model))
  second_entry = entry.build(second.model, analyze(second.model))

  assert first.model is not second.model
  assert type(first_entry) is not type(second_entry)
  assert type(first_entry).__bases__ == (first.model,)
  assert type(second_entry).__bases__ == (second.model,)
  assert type(first_entry).source_entry is type(second_entry).source_entry
  assert first_state() is not second_state()

  del first, first_entry
  gc.collect()
  assert first_state() is None
  assert second_state() is not None
