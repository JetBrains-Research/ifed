import math
from pathlib import Path
from typing import Dict, NamedTuple, Optional

import pytest
import torch

import ifed
import ifed.player as player


class DeviceSamples(ifed.Dataset):
  feature = ifed.Float()
  label = ifed.Integer()


class FixtureAgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


def _plan():
  return ifed.build_train(
    net=torch.nn.Linear(1, 2), source=DeviceSamples,
    target="label", loss=ifed.Loss.cross_entropy,
  )


def _store():
  return ifed.LocalDatastore(datasets=[DeviceSamples.from_rows([
    {"feature": -2.0, "label": 0}, {"feature": -1.0, "label": 0},
    {"feature": 1.0, "label": 1}, {"feature": 2.0, "label": 1},
  ])])


@pytest.mark.parametrize("detected", ["cpu", "mps", "cuda"])
def test_auto_uses_native_device_selection(monkeypatch, detected):
  monkeypatch.setattr(player, "detect_device", lambda: detected)
  assert player._resolve_device("auto") == detected


@pytest.mark.parametrize("device", ["gpu", "cuda:0", "CPU", "", None, True])
def test_unknown_device_is_rejected_without_native_detection(monkeypatch, device):
  def unexpected_detection():
    pytest.fail("invalid device should be rejected before native detection")

  monkeypatch.setattr(player, "detect_device", unexpected_detection)
  with pytest.raises(ValueError, match="choose 'auto', 'cpu', 'mps', or 'cuda'"):
    player._resolve_device(device)


@pytest.mark.parametrize("entry", ["play", "play_plan", "play_agent", "run_plan", "submit", "session"])
@pytest.mark.parametrize("device", ["mps", "cuda"])
def test_unavailable_device_fails_before_compilation(monkeypatch, tmp_path, entry, device):
  monkeypatch.setattr(player, "detect_device", lambda: "cpu")

  def unexpected_compile(*args, **kwargs):
    pytest.fail("unavailable device should be rejected before compilation")

  monkeypatch.setattr(player, "_compile", unexpected_compile)
  monkeypatch.setattr(player, "_compile_plan", unexpected_compile)
  with pytest.raises(ValueError, match=f"device='{device}' is unavailable"):
    if entry == "play":
      player.play(str(tmp_path), device=device)
    elif entry == "play_agent":
      player.play_agent(str(tmp_path), None, ("DeviceSamples", []), device=device)
    elif entry == "play_plan":
      player.play_plan(object(), device=device)
    elif entry == "run_plan":
      player.run_plan(object(), work_dir=str(tmp_path), device=device)
    elif entry == "submit":
      with ifed.submit(_plan(), _store(), device=device) as task:
        task.wait()
    else:
      with ifed.session(_plan(), _store(), device=device) as session:
        session.step(None).result()


@pytest.mark.parametrize("entry", [ifed.submit, ifed.session])
@pytest.mark.parametrize("device", ["cpu", "mps", "cuda"])
def test_remote_calls_reject_local_device_override(entry, device):
  with pytest.raises(ValueError, match="local execution only"):
    entry(_plan(), ifed.FederatedDatastore(server="https://ifed.example.org"), device=device)


@pytest.mark.parametrize("entry", ["submit", "session"])
@pytest.mark.parametrize("device", ["auto", "cpu", "mps", "cuda"])
def test_selected_device_reaches_real_native_rounds(monkeypatch, entry, device, capsys):
  detected = player.detect_device()
  if device in ("mps", "cuda") and device != detected:
    pytest.skip(f"native runtime detected {detected}, not {device}")
  expected = detected if device == "auto" else device
  if device == "cpu":
    def unexpected_detection():
      pytest.fail("an explicit CPU run must not use automatic GPU selection")
    monkeypatch.setattr(player, "detect_device", unexpected_detection)

  devices = []
  native_train = player.agent_train

  def record_train(**kwargs):
    devices.append(kwargs["device"])
    return native_train(**kwargs)

  monkeypatch.setattr(player, "agent_train", record_train)
  if entry == "submit":
    with ifed.submit(_plan(), _store(), iterations=2, device=device) as task:
      state = task.wait().result()
  else:
    with ifed.session(_plan(), _store(), device=device) as session:
      session.step(None).result()
      state = session.step(None).result()
  assert capsys.readouterr() == ("", "")
  assert devices == [expected, expected]
  assert state.round == 2
  assert state.metrics.scalars["n"] == 4
  assert math.isfinite(state.metrics.scalars["loss"])


@pytest.mark.parametrize("entry", ["play", "play_agent"])
def test_directory_player_can_force_cpu(monkeypatch, tmp_path, entry):
  fixture = str(Path(__file__).parent / "fixtures" / "frozen_params" / "plan.py")
  rows = [{"x": -1.0, "y": 0}, {"x": 1.0, "y": 1}]
  devices = []
  native_train = player.agent_train

  def record_train(**kwargs):
    devices.append(kwargs["device"])
    return native_train(**kwargs)

  monkeypatch.setattr(player, "agent_train", record_train)
  monkeypatch.setattr(player, "detect_device", lambda: "mps")
  if entry == "play":
    state = player.play(fixture, agents=[{"Xs": rows}], work_dir=str(tmp_path), device="cpu")
  else:
    state = player.play_agent(fixture, FixtureAgentState(None), ("Xs", rows), device="cpu")
  assert devices == ["cpu"]
  assert "trainable.weight" in state.params
