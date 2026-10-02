import json

import pytest
import torch
from torch import nn

import ifed
from ifed import player
from ifed._failures import AgentExecutionError
from ifed.compiler.device_compatibility import describe, validate


class Samples(ifed.Dataset):
  x = ifed.Float()
  y = ifed.Float()


def source(data: Samples) -> ifed.Rows:
  return {"x": data.x.tensor().unsqueeze(1), "y": data.y.tensor()}


def double_source(data: Samples) -> ifed.Rows:
  return {"x": data.x.tensor().double().unsqueeze(1), "y": data.y.tensor()}


class Net(nn.Module):
  def __init__(self, dtype=torch.float32, buffer_dtype=torch.float32, dynamic=False, dynamic_complex=False, failure=False):
    super().__init__()
    self.weight = nn.Parameter(torch.ones(1, 1, dtype=dtype))
    self.alias = self.weight
    self.register_buffer("scale", torch.ones(1, dtype=buffer_dtype))
    self.calls = 0
    self.dynamic = dynamic
    self.dynamic_complex = dynamic_complex
    self.failure = failure

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    self.calls += 1
    if self.calls == 2:
      if self.failure and x.device.type == "mps":
        raise ValueError("private value must not be reported")
      if self.dynamic:
        x = x.double().float()
      if self.dynamic_complex:
        x = x.to(torch.complex128).real.float()
    x = x.to(self.weight.dtype)
    return ((x @ self.weight + x @ self.alias) * 0.5 * self.scale.real.to(self.weight.dtype)).float()


def plan(net, rows=source):
  return ifed.build_train(net=net, source=rows, target="y", loss=ifed.Loss.mse, batch_size=1,
                          shuffle=False, strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Sgd(lr=0.1)))


def run(net, device, rows=source):
  data = Samples.from_columns(x=[1.0, 2.0, 3.0], y=[0.0, 0.0, 0.0])
  with ifed.submit(plan(net, rows), ifed.LocalDatastore(datasets=[data]),
                   device=device, iterations=2, progress=False) as task:
    return task.result()


@pytest.mark.parametrize("kind", ["MODEL_PARAMETER", "MODEL_BUFFER"])
@pytest.mark.parametrize("dtype", ["float64", "complex128"])
@pytest.mark.parametrize("device,accepted", [("gpu", False), ("mps", False), ("cuda", True), ("cpu", True)])
def test_target_dtype_validation(kind, dtype, device, accepted):
  config = {"deviceCompatibility": [{"kind": kind, "name": "net.weight", "dtype": dtype}]}
  if accepted or dtype == "float64":
    validate(config, device)
  else:
    with pytest.raises(ValueError, match=f"net.weight.*{dtype}"):
      validate(config, device)


def test_metadata_includes_frozen_parameters_and_buffers_without_values():
  net = Net(dtype=torch.float64, buffer_dtype=torch.complex128)
  net.weight.requires_grad_(False)
  metadata = describe(torch.jit.script(net))
  assert metadata == [
    {"kind": "MODEL_PARAMETER", "name": "weight", "dtype": "float64"},
    {"kind": "MODEL_BUFFER", "name": "scale", "dtype": "complex128"},
  ]
  validate({"deviceCompatibility": metadata, "flow": {"kind": "collect"}}, "gpu")


@pytest.mark.parametrize("device", ["gpu", "mps", "cuda"])
def test_complex64_is_in_common_gpu_set(device):
  validate({"deviceCompatibility": describe(Net(buffer_dtype=torch.complex64))}, device)


MPS = pytest.mark.skipif(not torch.backends.mps.is_available(), reason="MPS unavailable")


@MPS
@pytest.mark.parametrize("kind", ["complex_buffer", "dynamic", "dynamic_complex"])
def test_auto_fallback_matches_cpu_without_casts_or_duplicate_updates(kind):
  kwargs = {"dtype": torch.float64} if kind == "parameter" else {}
  if kind in ("buffer", "complex_buffer"):
    kwargs["buffer_dtype"] = torch.complex128 if kind == "complex_buffer" else torch.float64
  if kind in ("dynamic", "dynamic_complex"):
    kwargs[kind] = True
  rows = double_source if kind == "source" else source
  expected = run(Net(**kwargs), "cpu", rows)
  actual = run(Net(**kwargs), "auto", rows)
  assert actual.round == 2
  assert actual.params["weight"].dtype == expected.params["weight"].dtype
  torch.testing.assert_close(actual.params["weight"], expected.params["weight"], rtol=0, atol=0)


@MPS
def test_explicit_mps_rejects_known_dtype_before_materializing(monkeypatch):
  def unexpected(*args, **kwargs):
    pytest.fail("incompatible model must fail before dataset materialization")
  monkeypatch.setattr(player, "_materialize_agent", unexpected)
  with pytest.raises(ValueError, match="MPS.*net.scale.*complex128"):
    run(Net(buffer_dtype=torch.complex128), "mps")


@MPS
@pytest.mark.parametrize("kind,subject,name,dtype", [
  ("buffer", "MODEL_BUFFER", "net.scale", "COMPLEX128"),
])
def test_native_strict_diagnostic_contains_only_public_tensor_metadata(monkeypatch, kind, subject, name, dtype):
  native_train = player.agent_train
  def strict(**kwargs):
    kwargs["allow_cpu_fallback"] = False
    return native_train(**kwargs)
  monkeypatch.setattr(player, "agent_train", strict)
  net = Net(dtype=torch.float64) if kind == "parameter" else Net(buffer_dtype=torch.complex128) if kind == "buffer" else Net()
  with pytest.raises(AgentExecutionError) as caught:
    run(net, "auto", double_source if kind == "source" else source)
  error = caught.value
  assert error.reason == "MPS_DTYPE_UNSUPPORTED"
  assert error.hint == ""
  [observation] = error.context["fields"]
  assert observation["field"] == {"kind": subject, "dataset": None, "name": name}
  assert observation["actual"]["dtype"] == dtype
  assert set(observation["actual"]) == {"dtype", "shape"}


@MPS
def test_runtime_dtype_failure_does_not_fallback_for_explicit_mps():
  with pytest.raises(AgentExecutionError) as caught:
    run(Net(dynamic=True), "mps")
  assert caught.value.reason == "MPS_DTYPE_UNSUPPORTED"


@MPS
def test_undeclared_model_names_are_omitted_from_native_diagnostics(monkeypatch):
  native_train = player.agent_train
  def without_public_names(**kwargs):
    with open(kwargs["config_path"]) as handle:
      config = json.load(handle)
    config["deviceCompatibility"] = []
    with open(kwargs["config_path"], "w") as handle:
      json.dump(config, handle)
    kwargs["allow_cpu_fallback"] = False
    return native_train(**kwargs)
  monkeypatch.setattr(player, "agent_train", without_public_names)
  with pytest.raises(AgentExecutionError) as caught:
    run(Net(buffer_dtype=torch.complex128), "auto")
  assert caught.value.reason == "MPS_DTYPE_UNSUPPORTED"
  assert caught.value.context["fields"] == []


@MPS
def test_user_error_is_not_retried_on_cpu():
  with pytest.raises(AgentExecutionError) as caught:
    run(Net(failure=True), "auto")
  assert caught.value.reason == "UNKNOWN"
  assert "private value" not in str(caught.value)


@MPS
@pytest.mark.parametrize("kind", ["parameter", "buffer", "source"])
def test_mps_converts_double_by_default_and_reports_safe_warning(monkeypatch, kind):
  native_train = player.agent_train
  reports = []
  def capture(**kwargs):
    warnings = native_train(**kwargs)
    reports.append(warnings)
    return warnings
  monkeypatch.setattr(player, "agent_train", capture)
  def net():
    return Net(dtype=torch.float64) if kind == "parameter" else Net(buffer_dtype=torch.float64) if kind == "buffer" else Net()
  rows = double_source if kind == "source" else source
  expected = run(net(), "cpu", rows)
  assert all(not warning for warning in reports)
  reports.clear()
  actual = run(net(), "mps", rows)
  torch.testing.assert_close(actual.params["weight"].float(), expected.params["weight"].float(), rtol=1e-5, atol=1e-6)
  assert len(reports) == 2
  subject, name = {"parameter": ("MODEL_PARAMETER", "net.weight"),
                   "buffer": ("MODEL_BUFFER", "net.scale"),
                   "source": ("SOURCE_OUTPUT", "x")}[kind]
  for warnings in reports:
    assert any(w == {"reason": "MPS_PRECISION_REDUCED", "stage": "TRAINING",
                     "field": {"kind": subject, "dataset": None, "name": name}} for w in warnings)
    assert all(set(w) == {"reason", "stage", "field"} for w in warnings)
  reports.clear()
  run(Net(), "mps")
  assert reports == [[], []]


@MPS
@pytest.mark.parametrize("strategy", [ifed.FedSgd(lr=0.01), ifed.FedAvg(optimizer=ifed.Optimizer.Adam(lr=0.01))])
def test_mps_double_exports_preserve_parameter_and_gradient_schema(strategy):
  data = Samples.from_columns(x=[1.0, 2.0, 3.0], y=[0.0, 0.0, 0.0])
  def execute(device):
    built = ifed.build_train(net=Net(dtype=torch.float64), source=source, target="y", loss=ifed.Loss.mse,
                             shuffle=False, batch_size=None, strategy=strategy)
    with ifed.submit(built, ifed.LocalDatastore(datasets=[data]), device=device, iterations=2, progress=False) as task:
      return task.result()
  expected = execute("cpu")
  actual = execute("mps")
  assert actual.params["weight"].dtype == torch.float64
  torch.testing.assert_close(actual.params["weight"], expected.params["weight"], rtol=1e-5, atol=1e-6)


@MPS
def test_precision_warnings_omit_undeclared_names(monkeypatch):
  native_train = player.agent_train
  reports = []
  def capture(**kwargs):
    with open(kwargs["config_path"]) as handle:
      config = json.load(handle)
    config["deviceCompatibility"] = []
    with open(kwargs["config_path"], "w") as handle:
      json.dump(config, handle)
    warnings = native_train(**kwargs)
    reports.extend(warnings)
    return warnings
  monkeypatch.setattr(player, "agent_train", capture)
  run(Net(dtype=torch.float64), "mps")
  assert reports
  assert all(w["field"] is None for w in reports)
