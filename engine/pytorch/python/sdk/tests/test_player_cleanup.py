"""Player-owned scratch is scoped to a call; caller-owned artifacts remain available."""

from pathlib import Path
from types import SimpleNamespace
from typing import Dict, NamedTuple, Optional

import pytest
import torch

import ifed.player as player
from ifed.compiler import Compiler, load


FIXTURE = Path(__file__).parent / "fixtures" / "frozen_params"
ROWS = [{"x": -1.0, "y": 0}, {"x": 1.0, "y": 1}]


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


@pytest.fixture
def invoke():
  loaded = load(str(FIXTURE))
  plan = SimpleNamespace(model=loaded.model, init=loaded.init, **loaded.callbacks)

  def call(entry, **kwargs):
    options = dict(device="cpu", progress=False, **kwargs)
    if entry == "play_agent":
      return player.play_agent(str(FIXTURE), AgentState(None), ("Xs", ROWS), **options)
    if entry == "play":
      return player.play(str(FIXTURE), agents=[{"Xs": ROWS}], **options)
    return player.play_plan(plan, agents=[{"Xs": ROWS}], **options)

  return call


@pytest.fixture
def scratch_dirs(monkeypatch, tmp_path):
  # Keep a regression from leaking outside pytest's own temporary directory.
  monkeypatch.setattr(player.tempfile, "tempdir", str(tmp_path))
  paths = []

  def record(compile_fn):
    def compile(*args, **kwargs):
      work_dir = Path(args[1])
      assert work_dir.is_dir()
      (work_dir / "partial-artifact").touch()
      paths.append(work_dir)
      return compile_fn(*args, **kwargs)
    return compile

  monkeypatch.setattr(player, "_compile", record(player._compile))
  monkeypatch.setattr(player, "_compile_plan", record(player._compile_plan))
  return paths


@pytest.mark.parametrize("entry", ["play", "play_plan", "play_agent"])
def test_scratch_is_removed_and_returned_tensors_remain_usable(invoke, scratch_dirs, entry):
  state = invoke(entry)

  assert len(scratch_dirs) == 1
  assert not scratch_dirs[0].exists()
  assert "trainable.weight" in state.params
  for tensor in state.params.values():
    assert torch.isfinite(tensor + 1).all()


@pytest.mark.parametrize("entry", ["play", "play_plan", "play_agent"])
@pytest.mark.parametrize("stage,error_type", [
  ("compile", RuntimeError),
  ("materialize", RuntimeError),
  ("train", RuntimeError),
  ("train", KeyboardInterrupt),
  ("decode", RuntimeError),
])
def test_scratch_is_removed_on_failure(monkeypatch, invoke, scratch_dirs, entry, stage, error_type):
  failure = error_type("player failed")

  def fail(*args, **kwargs):
    raise failure

  if stage == "compile":
    monkeypatch.setattr(Compiler, "compile", fail)
  else:
    attribute = {"materialize": "_materialize_agent", "train": "agent_train", "decode": "load_state"}[stage]
    monkeypatch.setattr(player, attribute, fail)

  with pytest.raises(error_type) as caught:
    invoke(entry)

  assert caught.value is failure
  assert len(scratch_dirs) == 1
  assert not scratch_dirs[0].exists()


@pytest.mark.parametrize("entry", ["play", "play_plan"])
@pytest.mark.parametrize("fail_training", [False, True])
def test_explicit_work_dir_is_preserved(monkeypatch, tmp_path, invoke, entry, fail_training):
  work_dir = tmp_path / "artifacts"
  work_dir.mkdir()
  sentinel = work_dir / "caller-owned"
  sentinel.write_text("keep me")

  if fail_training:
    def fail(**kwargs):
      raise RuntimeError("training failed")

    monkeypatch.setattr(player, "agent_train", fail)
    with pytest.raises(RuntimeError, match="training failed"):
      invoke(entry, work_dir=str(work_dir))
  else:
    invoke(entry, work_dir=str(work_dir))
    assert (work_dir / "server_state.pt").is_file()

  assert sentinel.read_text() == "keep me"
  assert (work_dir / "build" / "agent" / "model.pt").is_file()
  assert (work_dir / "datasets" / "0" / "Xs.safetensors").is_file()
