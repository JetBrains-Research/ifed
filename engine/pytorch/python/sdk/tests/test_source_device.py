from typing import Dict, List, NamedTuple

import pytest
import torch
from torch import nn

import ifed


DEVICES = [
  "cpu",
  pytest.param("mps", marks=pytest.mark.skipif(
    not torch.backends.mps.is_available(), reason="MPS unavailable")),
  pytest.param("cuda", marks=pytest.mark.skipif(
    not torch.cuda.is_available(), reason="CUDA unavailable")),
]


class DeviceRows(ifed.Dataset):
  value = ifed.Float()
  target = ifed.Float()


class BufferedSource(ifed.Source):
  def __init__(self):
    super().__init__()
    self.register_buffer("scale", torch.tensor([2.0]))
    self.frozen = nn.Linear(1, 1, bias=False)
    self.frozen.weight = nn.Parameter(torch.tensor([[3.0]]), requires_grad=False)
    self.calls = 0

  def forward(self, data: DeviceRows) -> Dict[str, torch.Tensor]:
    self.calls += 1
    if self.calls != 1 or self.training:
      raise RuntimeError("source must start fresh in eval mode")
    if self.scale.device.type != "cpu" or self.frozen.weight.device.type != "cpu":
      raise RuntimeError("source state must be on CPU")
    values = data.value.tensor()
    if bool((values < 0).any()):
      raise ValueError("negative input")
    return {"x": self.frozen(values.unsqueeze(1) * self.scale),
            "target": data.target.tensor()}


class DeviceNet(nn.Module):
  def __init__(self, expected_device: str = ""):
    super().__init__()
    self.expected_device = expected_device
    self.weight = nn.Parameter(torch.ones(1, 1))

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    if self.expected_device and x.device.type != self.expected_device:
      raise RuntimeError("network did not run on the requested device")
    return x @ self.weight


def _data(value=1.0):
  return DeviceRows.from_rows([{"value": value, "target": 0.0}, {"value": 2.0, "target": 0.0}])


def _run(plan, device, data=None, iterations=1):
  store = ifed.LocalDatastore(datasets=[_data() if data is None else data])
  with ifed.submit(plan, store, device=device, iterations=iterations) as task:
    return task.wait().result()


@pytest.mark.parametrize("device", DEVICES)
@pytest.mark.parametrize("baked_on_device", [False, True])
def test_native_source_uses_cpu_then_training_uses_requested_device(device, baked_on_device):
  source = BufferedSource().to(device if baked_on_device else "cpu")
  plan = ifed.build_train(net=DeviceNet(device), source=source, loss=ifed.Loss.mse, batch_size=1)
  state = _run(plan, device, iterations=2)
  assert state.round == 2
  assert state.metrics.scalars["n"] == pytest.approx(2.0)
  assert set(state.params) == {"weight"}
  assert torch.isfinite(state.params["weight"]).all()
  assert not torch.equal(state.params["weight"], torch.ones(1, 1))
  assert source.calls == 0
  assert source.scale.device.type == (device if baked_on_device else "cpu")


@pytest.mark.parametrize("device", DEVICES)
def test_local_scoring_resets_cpu_source_between_devices_and_failures(device):
  source = BufferedSource().to(device)
  plan = ifed.build_train(net=DeviceNet(), source=source, loss=ifed.Loss.mse, batch_size=1)
  params = {"weight": torch.ones(1, 1)}
  for target_device in ("cpu", device, "cpu", device):
    assert plan.loss(params, _data(), device=target_device) == pytest.approx(90.0)
    with pytest.raises(ValueError, match="negative input"):
      plan.loss(params, _data(-1.0), device=target_device)
    assert plan.loss(params, _data(), device=target_device) == pytest.approx(90.0)
  assert source.calls == 0
  assert source.scale.device.type == device
  assert source.training



def squared_error(output: torch.Tensor, target: torch.Tensor) -> Dict[str, float]:
  return {"squared": float(((output.squeeze(-1) - target) ** 2).mean())}


@pytest.mark.parametrize("device", DEVICES)
def test_native_evaluation_uses_cpu_source_and_requested_network_device(device):
  plan = ifed.build_evaluate(
    net=DeviceNet(device), source=BufferedSource().to(device), evaluate=squared_error,
    metrics=ifed.Metrics().register(avg=["squared"]), batch_size=1,
  )
  state = _run(plan, device)
  assert state.metrics.scalars["squared"] == pytest.approx(90.0)


class Total(NamedTuple):
  value: float


class BufferedMapper(ifed.Mapper):
  def __init__(self):
    super().__init__()
    self.source = BufferedSource()

  def forward(self, data: DeviceRows) -> Total:
    return Total(float(self.source(data)["x"].sum()))


def total(states: List[Total]) -> Total:
  return Total(sum(state.value for state in states))


@pytest.mark.parametrize("device", DEVICES)
def test_native_collection_keeps_tensor_preprocessing_on_cpu(device):
  plan = ifed.build_collect(map=BufferedMapper().to(device), reduce=total)
  assert _run(plan, device).value == pytest.approx(18.0)


@pytest.mark.parametrize("device", DEVICES)
def test_native_source_failure_does_not_break_the_next_task(device):
  from ifed._failures import AgentExecutionError

  plan = ifed.build_train(net=DeviceNet(device), source=BufferedSource(), loss=ifed.Loss.mse)
  with pytest.raises(AgentExecutionError) as caught:
    _run(plan, device, _data(-1.0))
  assert caught.value.stage == "SOURCE_PREPARATION"
  assert _run(plan, device).metrics.scalars["n"] == pytest.approx(2.0)
