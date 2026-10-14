"""Resume client-side optimization before and after saving client state."""

import importlib.util
from concurrent.futures import Future
from pathlib import Path
from types import SimpleNamespace

import pytest
import torch


@pytest.mark.parametrize("saved_after_apply", [False, True])
def test_client_optimizer_resume_applies_each_gradient_once(tmp_path, monkeypatch, saved_after_apply):
  script = Path(__file__).resolve().parents[5] / "examples/pytorch-client-optimizer/iris.py"
  spec = importlib.util.spec_from_file_location("client_optimizer_example", script)
  example = importlib.util.module_from_spec(spec)
  spec.loader.exec_module(example)
  monkeypatch.setattr(example, "__file__", str(tmp_path / "iris.py"))
  net = example.IrisNet()
  expected = example.ClientOptimizer(net, example.LR)
  gradients = {name: torch.full_like(tensor, 0.1) for name, tensor in expected.weights.items()}
  state_path = tmp_path / "client.pt"
  if not saved_after_apply:
    example.save_client_state(state_path, "session-1", expected, 0)
  first_weights = expected.apply(gradients)
  if saved_after_apply:
    example.save_client_state(state_path, "session-1", expected, 1)
  second_weights = expected.apply(gradients)

  def state(round):
    return SimpleNamespace(round=round, params=gradients, metrics=SimpleNamespace(after_train=lambda _: 0.5))

  class RestoredSession:
    task_id = "session-1"
    iteration = 1
    steps = 0

    def __enter__(self):
      return self

    def __exit__(self, *args):
      pass

    def result(self):
      return state(1)

    def step(self, supplied):
      self.steps += 1
      self.iteration += 1
      assert supplied.round == 1
      for name, tensor in supplied.params.items():
        assert torch.equal(tensor, first_weights[name])
      future = Future()
      future.set_result(state(2))
      return future

  restored = RestoredSession()
  def open_session(plan, store, **kwargs):
    assert isinstance(plan, example.ifed.Plan)
    assert store.server == "https://ifed.example.org"
    assert kwargs == {"attach_to": "session-1", "cancel_on_exit": True,
                      "metrics": None, "metrics_project": None, "keep": False,
                      "device": "auto", "progress": "auto"}
    return restored

  monkeypatch.setattr(example.ifed, "session", open_session)
  assert example.main([str(script), "--server", "https://ifed.example.org", "--attach-to", "session-1", "--iterations", "2",
                       "--state", str(state_path)]) == 0
  assert restored.steps == 1
  saved = torch.load(state_path, weights_only=True)
  assert saved["task_id"] == "session-1" and saved["round"] == 2
  for name, tensor in saved["weights"].items():
    assert torch.equal(tensor, second_weights[name])
