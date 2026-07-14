"""FunctionalModel: validation, codegen, and TorchScript compilability."""
from typing import Dict

import pytest
import torch

import ifed
from ifed import Float, FunctionalModel


class Points(ifed.Dataset):
  x = Float()
  y = Float()


def loss_fn(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
  pred = data["x"].unsqueeze(1) @ params["w"] + params["b"]
  return ((pred.squeeze(-1) - data["y"]) ** 2).mean()


def forward_fn(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return data["x"].unsqueeze(1) @ params["w"] + params["b"]


def explicit_loss_fn(
  params: Dict[str, torch.Tensor], output: torch.Tensor, data: Dict[str, torch.Tensor]
) -> torch.Tensor:
  return ((output.squeeze(-1) - data["y"]) ** 2).mean()


def _model(**kwargs):
  loss = kwargs.pop("loss", loss_fn)
  defaults = dict(
    params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
    data=Points,
    batch_size=4,
  )
  defaults.update(kwargs)
  return FunctionalModel(loss=loss, **defaults)


def test_rejects_lambda():
  with pytest.raises(ValueError, match="lambda"):
    FunctionalModel(loss=lambda p, d: p, params={"w": torch.zeros(1)}, data=Points)


def test_rejects_wrong_arity():
  def bad(params):
    return params

  with pytest.raises(ValueError, match="exactly"):
    FunctionalModel(loss=bad, params={"w": torch.zeros(1)}, data=Points)


def test_rejects_bad_param_keys():
  with pytest.raises(ValueError, match="identifier"):
    _model(params={"w.nested": torch.zeros(1)})
  with pytest.raises(ValueError, match="reserved"):
    _model(params={"_private": torch.zeros(1)})
  with pytest.raises(ValueError, match="torch.Tensor"):
    _model(params={"w": [1.0]})


def test_rejects_non_dataset_data():
  with pytest.raises(ValueError, match="Dataset"):
    _model(data=dict)


def test_rejects_non_train_flow():
  with pytest.raises(ValueError, match="Flow.Train"):
    _model(flow=ifed.Flow.Evaluate())


def test_plan_source_shape():
  source = _model().plan_source()
  assert "class Points(ifed.Dataset):" in source
  assert "def loss_fn(" in source
  assert "Flow.Train(optimizer=None, local_epochs=1, shuffle=True)" in source
  assert 'params: Dict[str, torch.Tensor] = {"w": self.w, "b": self.b}' in source
  assert "return loss_fn(params, data)" in source
  # identity loss: forward output IS the loss
  assert "def loss(self, output: torch.Tensor" in source


def test_positional_loss_is_a_deprecated_adapter():
  with pytest.warns(DeprecationWarning, match="loss="):
    model = FunctionalModel(
      loss_fn,
      params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
      data=Points,
    )
  assert "return loss_fn(params, data)" in model.plan_source()


def test_explicit_forward_plan_source_shape():
  source = _model(forward=forward_fn, loss=explicit_loss_fn).plan_source()
  assert "def forward_fn(" in source
  assert "def explicit_loss_fn(" in source
  assert "return forward_fn(params, data)" in source
  assert "return explicit_loss_fn(params, output, data)" in source
  assert source.count('params: Dict[str, torch.Tensor] = {"w": self.w, "b": self.b}') == 2


def test_rejects_bad_explicit_forward_signatures():
  def bad_forward(params):
    return params

  with pytest.raises(ValueError, match="forward must take exactly"):
    _model(forward=bad_forward)

  def bad_loss(params, output):
    return output

  with pytest.raises(ValueError, match="loss must take exactly"):
    _model(forward=forward_fn, loss=bad_loss)


def test_optimizer_passthrough_source():
  source = _model(flow=ifed.Flow.Train(optimizer=ifed.Optimizer.Adam(lr=0.01))).plan_source()
  assert "Optimizer.Adam(lr=0.01" in source


def test_generated_plan_compiles(tmp_path):
  """The generated plan passes the real ifed_compiler / torch.jit pipeline."""
  from ifed_compiler import compile_plan

  plan_path = _model().generate_plan(str(tmp_path / "plan"))
  compile_plan(plan_path, output_dir=str(tmp_path / "build"))
  assert (tmp_path / "build" / "agent" / "model.pt").exists()
  config = (tmp_path / "build" / "agent" / "config.json").read_text()
  assert "FunctionalLossModel" in config
  assert "Points" in config


def test_explicit_forward_generated_plan_compiles(tmp_path):
  """The explicit-forward form passes the real ifed_compiler / TorchScript pipeline."""
  from ifed_compiler import compile_plan

  plan_path = _model(forward=forward_fn, loss=explicit_loss_fn).generate_plan(
    str(tmp_path / "plan")
  )
  compile_plan(plan_path, output_dir=str(tmp_path / "build"))
  assert (tmp_path / "build" / "agent" / "model.pt").exists()
