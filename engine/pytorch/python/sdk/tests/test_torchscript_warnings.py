"""IFED stays on TorchScript, so its own torch.jit calls must not warn the plan author."""

import os
import warnings

import pytest
import torch

from ifed import _torchscript
from ifed.compiler import compile_plan

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
PLAN = os.path.join(FIXTURES, "canon_plan.py")


def test_compiling_a_plan_emits_no_future_warning(tmp_path):
  with warnings.catch_warnings(record=True) as caught:
    warnings.simplefilter("always")
    compile_plan(PLAN, output_dir=str(tmp_path))
  offenders = [str(w.message) for w in caught if issubclass(w.category, FutureWarning)]
  assert not offenders, offenders


def test_wrapped_script_save_load_emit_no_future_warning(tmp_path):
  class Tiny(torch.nn.Module):
    def forward(self, x: torch.Tensor) -> torch.Tensor:
      return x + 1

  path = str(tmp_path / "tiny.pt")
  with warnings.catch_warnings(record=True) as caught:
    warnings.simplefilter("always")
    scripted = _torchscript.script(Tiny())
    _torchscript.save(scripted, path)
    _torchscript.load(path)
  assert not [w for w in caught if issubclass(w.category, FutureWarning)]


def test_the_wrappers_mute_only_torchs_own_deprecation(monkeypatch):
  """All warnings come from inside the wrapped call, where the ignore filter is active."""

  def warner(*args, **kwargs):
    warnings.warn("`torch.jit.save` is deprecated", FutureWarning)
    warnings.warn("from inside", UserWarning)
    warnings.warn("an unrelated future change", FutureWarning)

  monkeypatch.setattr(torch.jit, "save", warner)
  with warnings.catch_warnings(record=True) as caught:
    warnings.simplefilter("always")
    before = list(warnings.filters)
    _torchscript.save()
    assert list(warnings.filters) == before, "the wrapper leaked its filter to the caller"
  seen = [str(w.message) for w in caught]
  assert "from inside" in seen
  assert "an unrelated future change" in seen
  assert not [m for m in seen if "deprecated" in m]


def test_the_wrappers_let_torchs_python_314_notice_through(monkeypatch):
  """The one FutureWarning a plan author must not lose: TorchScript may break on 3.14+."""
  notice = "`torch.jit.script` is not supported in Python 3.14+ and may break."

  def warner(*args, **kwargs):
    warnings.warn(notice, FutureWarning)

  monkeypatch.setattr(torch.jit, "script", warner)
  with warnings.catch_warnings(record=True) as caught:
    warnings.simplefilter("always")
    _torchscript.script()
  assert notice in [str(w.message) for w in caught]


@pytest.mark.parametrize("call", ["script", "save", "load"])
def test_the_bare_torch_jit_calls_do_warn(call, tmp_path):
  """Positive control: without it this file goes green on a torch that stopped warning."""
  path = str(tmp_path / "control.pt")
  scripted = _torchscript.script(torch.nn.Identity())
  _torchscript.save(scripted, path)
  bare = {
    "script": lambda: torch.jit.script(torch.nn.Identity()),
    "save": lambda: torch.jit.save(scripted, path),
    "load": lambda: torch.jit.load(path),
  }[call]

  with warnings.catch_warnings(record=True) as caught:
    warnings.simplefilter("always")
    bare()
  assert [w for w in caught if issubclass(w.category, FutureWarning)]
