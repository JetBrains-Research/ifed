import json
from pathlib import Path
from typing import Dict, NamedTuple, Optional

import pytest
import torch

import ifed
from ifed.agent import train
from ifed.compiler import Compiler
from ifed._wire import IFED_MAGIC, payload_of, save_agent_state


class ParameterState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  device: str


class ParameterModel(ifed.FederatedModel):
  def __init__(self):
    super().__init__(flow=ifed.Flow.Train(optimizer=None, shuffle=False), batch_size=2)
    self.active = torch.nn.Parameter(torch.ones(1))
    self.unused = torch.nn.Parameter(torch.full((2, 3), 1.25))
    self.frozen = torch.nn.Parameter(torch.ones(1), requires_grad=False)

  def source(self) -> Dict[str, torch.Tensor]:
    return {"x": torch.arange(1, 4, dtype=torch.float32)}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return data["x"] * self.active

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return output.sum()

  def load(self, state: ParameterState) -> None:
    ifed.load_params(state.params)

  def dump(self) -> ParameterState:
    params = ifed.dump_params()
    assert "frozen" not in params
    assert params["unused"].device == self.unused.device
    assert params["unused"].dtype == self.unused.dtype
    assert not params["unused"].requires_grad
    return ParameterState(params, str(self.unused.device))


@pytest.fixture(scope="module")
def compiled(tmp_path_factory):
  return Compiler(output_dir=str(tmp_path_factory.mktemp("unused-gradients"))).compile(model=ParameterModel)


DEVICES_AND_DTYPES = [
  ("cpu", torch.float32),
  ("cpu", torch.float64),
  pytest.param("mps", torch.float32, marks=pytest.mark.skipif(
    not torch.backends.mps.is_available(), reason="MPS unavailable")),
  pytest.param("cuda", torch.float32, marks=pytest.mark.skipif(
    not torch.cuda.is_available(), reason="CUDA unavailable")),
]


@pytest.mark.parametrize("device,dtype", DEVICES_AND_DTYPES)
@pytest.mark.parametrize("optimizer", [None, {"type": "sgd", "lr": 0.1}])
def test_native_unused_parameters_export_zero_gradients_or_unchanged_weights(compiled, tmp_path, device, dtype, optimizer):
  model = torch.jit.load(compiled.model_pt).to(dtype=dtype)
  model_path = tmp_path / "model.pt"
  torch.jit.save(model, str(model_path))
  config = json.loads(Path(compiled.config_json).read_text())
  config["flow"]["optimizer"] = optimizer
  config_path = tmp_path / "config.json"
  config_path.write_text(json.dumps(config))
  state_path = tmp_path / "input.state"
  save_agent_state(ParameterState(None, "cpu"), str(state_path), str(Path(compiled.server_dir) / "state_codec.pt"))
  output = tmp_path / "output.state"
  train(str(model_path), str(config_path), str(state_path), str(tmp_path), str(output), device=device)
  params, actual_device = torch._C._pickle_load_obj(payload_of(str(output), IFED_MAGIC))

  assert set(params) == {"active", "unused"}
  assert actual_device.split(":")[0] == device
  expected_unused = torch.zeros(2, 3, dtype=dtype) if optimizer is None else torch.full((2, 3), 1.25, dtype=dtype)
  torch.testing.assert_close(params["unused"], expected_unused)
  torch.testing.assert_close(params["active"], torch.tensor([6.0 if optimizer is None else 0.4], dtype=dtype))
