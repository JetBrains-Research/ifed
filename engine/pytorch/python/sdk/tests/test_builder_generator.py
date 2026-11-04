"""Dataset-free training through the builder, compiler and native agent runtime."""

import inspect
import json
from pathlib import Path

import pytest
import torch
from torch import nn

import ifed
from ifed.compiler import Compiler
from ifed._failures import AgentExecutionError


def generated() -> ifed.Rows:
  x = torch.arange(1, 7, dtype=torch.float32).unsqueeze(1)
  return {"x": x, "target": 2.0 * x.squeeze(1)}


class Generator(ifed.Source):
  def __init__(self):
    super().__init__()
    self.register_buffer("scale", torch.tensor(2.0))

  def forward(self) -> ifed.Rows:
    x = torch.arange(1, 7, dtype=torch.float32).unsqueeze(1)
    return {"x": x, "target": self.scale * x.squeeze(1)}


class Net(nn.Module):
  def __init__(self):
    super().__init__()
    self.weight = nn.Parameter(torch.zeros(1))

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x * self.weight


def build(generator=generated, **kwargs):
  return ifed.build_train(net=Net(), generator=generator, loss=ifed.Loss.mse, **kwargs)


@pytest.mark.parametrize("as_module", [False, True])
def test_generator_compiles_with_a_dataset_free_source_entry(as_module, tmp_path):
  plan = build(Generator() if as_module else generated)
  assert plan.model._ifed_datasets == ()
  assert list(inspect.signature(plan.model.source).parameters) == ["self"]
  compiled = Compiler(output_dir=str(tmp_path)).compile(model=plan.model)
  assert json.loads(Path(compiled.config_json).read_text())["datasets"] == {}
  model = torch.jit.load(compiled.model_pt)
  assert len(model.source_entry.schema.arguments) == 1  # self, no dataset handles
  out = model.source_entry()
  torch.testing.assert_close(out["target"], generated()["target"])
  assert model.seen.item() == 6


@pytest.mark.parametrize("as_module", [False, True])
@pytest.mark.parametrize("strategy", [ifed.FedAvg(local_epochs=3), ifed.FedSgd(lr=0.01)])
@pytest.mark.parametrize("evaluate", [False, True])
def test_generator_trains_without_datasets_and_counts_rows_once(as_module, strategy, evaluate):
  kwargs = {}
  if evaluate:
    kwargs = {"evaluate": score, "metrics": ifed.Metrics().register(avg=["mse"])}
  plan = build(Generator() if as_module else generated, strategy=strategy, batch_size=2, **kwargs)
  with ifed.submit(plan, ifed.LocalDatastore(), iterations=2, device="cpu") as task:
    state = task.result()
  assert state.round == 2
  assert state.params["weight"].item() > 0
  assert set(state.params) == {"weight"}
  expected = 4 if evaluate and isinstance(strategy, ifed.FedSgd) else 6
  assert state.metrics.scalars["n"] == pytest.approx(expected)
  assert state.metrics.scalars["loss"] > 0
  if evaluate:
    assert state.metrics.scalars["after_train_mse"] >= 0


def score(output: torch.Tensor, target: torch.Tensor) -> ifed.Scores:
  return {"mse": float(((output.squeeze(1) - target) ** 2).mean().item())}


@pytest.mark.parametrize("as_module", [False, True])
def test_generator_local_loss_uses_no_datasets(as_module):
  plan = build(Generator() if as_module else generated, batch_size=2)
  assert plan.loss(plan.init_state.params, []) == pytest.approx(float(generated()["target"].square().mean()))
  with pytest.raises(ValueError, match=r"dataset=\[\]"):
    plan.loss(plan.init_state.params, object())


def test_source_and_generator_are_mutually_exclusive():
  with pytest.raises(ValueError, match="exactly one of source= or generator="):
    build(source=generated)


def test_source_or_generator_is_required():
  with pytest.raises(ValueError, match="exactly one of source= or generator="):
    ifed.build_train(net=Net(), loss=ifed.Loss.mse)


@pytest.mark.parametrize("bad", [42, object(), nn.Identity(), ifed.Source()])
def test_invalid_generator_types_fail_at_build_time(bad):
  with pytest.raises((TypeError, ValueError)):
    build(bad)


def test_a_dataset_class_cannot_be_a_generator():
  class Data(ifed.Dataset):
    x = ifed.Float()

  with pytest.raises(TypeError, match="generator="):
    build(Data)


@pytest.mark.parametrize("as_module", [False, True])
def test_generator_cannot_take_dataset_arguments(as_module):
  def wrong(data) -> ifed.Rows:
    return {}

  class Wrong(ifed.Source):
    def forward(self, data) -> ifed.Rows:
      return {}

  with pytest.raises(ValueError, match="generator=.*0 parameters.*takes 1"):
    build(Wrong() if as_module else wrong)


def test_generator_cannot_hold_trainable_parameters():
  generator = Generator()
  generator.register_parameter("weight", nn.Parameter(torch.ones(1)))
  with pytest.raises(ValueError, match="trainable parameter"):
    build(generator)


def test_generator_checks_required_columns():
  def missing() -> ifed.Rows:
    return {"x": torch.ones(3, 1)}

  with pytest.raises(ValueError, match="missing 'target'"):
    build(missing).model().source()


@pytest.mark.parametrize("mode,reason", [
  (0, "SOURCE_EMPTY"), (1, "SOURCE_RANK_INVALID"), (2, "SOURCE_ROW_COUNT_MISMATCH"),
])
def test_invalid_generated_rows_keep_native_source_diagnostics(mode, reason):
  class Invalid(ifed.Source):
    def __init__(self, mode: int):
      super().__init__()
      self.mode = mode

    def forward(self) -> ifed.Rows:
      if self.mode == 0:
        return {"x": torch.empty(0, 1), "target": torch.empty(0)}
      if self.mode == 1:
        return {"x": torch.ones(3, 1), "target": torch.tensor(1.0)}
      return {"x": torch.ones(3, 1), "target": torch.ones(2)}

  with ifed.submit(build(Invalid(mode)), ifed.LocalDatastore(), device="cpu") as task:
    with pytest.raises(AgentExecutionError) as caught:
      task.result()
  assert caught.value.reason == reason
