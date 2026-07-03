"""LocalClient end-to-end: real compile, real pickles, real native training.

Skips cleanly when the native agent bridge is unavailable (it requires the
built or published `ifed-native` libs).
"""

from typing import Dict, List, NamedTuple

import pytest
import torch

import ifed
from ifed import Float
from ifed_client import AgentState, LocalClient, RoundInput, RoundMarker


def _bridge_available() -> bool:
  try:
    from ifed_native import _find_native_lib

    _find_native_lib()
    return True
  except Exception:
    return False


pytestmark = pytest.mark.skipif(not _bridge_available(), reason="native agent bridge unavailable")


class Iris(ifed.Dataset):
  sepal_length = Float()
  sepal_width = Float()


def loss_fn(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
  pred = data["sepal_length"].unsqueeze(1) @ params["w"] + params["b"]
  return ((pred.squeeze(-1) - data["sepal_width"]) ** 2).mean()


class ClippedResult(NamedTuple):
  grads: Dict[str, torch.Tensor]
  count: int


def clipped_aggregate(states: List[AgentState]) -> ClippedResult:
  clipping_norm = 1.0
  total: Dict[str, torch.Tensor] = {}
  for state in states:
    flat = torch.cat([g.flatten() for g in state.params.values()])
    scale = min(1.0, clipping_norm / (float(flat.norm()) + 1e-12))
    for key, grad in state.params.items():
      clipped = grad * scale
      total[key] = total[key] + clipped if key in total else clipped
  return ClippedResult(grads=total, count=len(states))


def clipped_finalize(aggr: ClippedResult, marker: RoundMarker) -> ClippedResult:
  return aggr


def _records(offset):
  return [
    {"sepal_length": torch.tensor(4.0 + 0.3 * i + offset), "sepal_width": torch.tensor(3.0 + 0.1 * i)}
    for i in range(6)
  ]


def _model():
  return ifed.FunctionalModel(
    loss_fn,
    params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
    data=Iris,
    batch_size=16,
  )


def test_default_callbacks_return_gradient_sums():
  local = LocalClient(datasets=[{"Iris": _records(0.0)}, {"Iris": _records(1.0)}])
  with local.create_task(_model(), iterations=5) as task:
    out = task.run_iteration()   # init: zero params template
    assert out.count == 2
    # sum of per-agent full-batch FedSGD gradients equals autograd over each split
    expected = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}
    for offset in (0.0, 1.0):
      w = torch.zeros(1, 1, requires_grad=True)
      b = torch.zeros(1, requires_grad=True)
      x = torch.stack([r["sepal_length"] for r in _records(offset)])
      y = torch.stack([r["sepal_width"] for r in _records(offset)])
      loss_fn({"w": w, "b": b}, {"sepal_length": x, "sepal_width": y}).backward()
      expected = {"w": expected["w"] + w.grad, "b": expected["b"] + b.grad}
    assert torch.allclose(out.grads["w"], expected["w"], atol=1e-5)
    assert torch.allclose(out.grads["b"], expected["b"], atol=1e-5)


def test_per_client_clipping_training_loop_converges():
  local = LocalClient(datasets=[{"Iris": _records(0.0)}, {"Iris": _records(1.0)}])
  with local.create_task(
    _model(), iterations=20, aggregate=clipped_aggregate, finalize=clipped_finalize,
  ) as task:
    params = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}

    def total_loss(p):
      x = torch.cat([torch.stack([r["sepal_length"] for r in _records(o)]) for o in (0.0, 1.0)])
      y = torch.cat([torch.stack([r["sepal_width"] for r in _records(o)]) for o in (0.0, 1.0)])
      return float(loss_fn(p, {"sepal_length": x, "sepal_width": y}))

    initial = total_loss(params)
    for _ in range(8):
      out = task.run_iteration(RoundInput(params=params))
      assert isinstance(out, ClippedResult)
      flat = torch.cat([g.flatten() for g in out.grads.values()])
      # per-client clipping bounds the aggregate norm by count * clipping_norm
      assert float(flat.norm()) <= out.count * 1.0 + 1e-5
      params = {k: params[k] - 0.02 * out.grads[k] / out.count for k in params}
    assert total_loss(params) < initial


def test_iteration_bound_enforced():
  local = LocalClient(datasets=[{"Iris": _records(0.0)}])
  task = local.create_task(_model(), iterations=1)
  task.run_iteration()
  with pytest.raises(Exception, match="exceeded"):
    task.run_iteration(RoundInput(params={"w": torch.zeros(1, 1), "b": torch.zeros(1)}))
