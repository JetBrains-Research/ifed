"""TorchScript deprecations are muted without hiding unrelated warnings."""

import os
import subprocess
import sys
import warnings

import pytest
import torch

from ifed import _torchscript
from ifed.compiler import compile_plan

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
PLAN = os.path.join(FIXTURES, "canon_plan.py")


def test_import_suppresses_direct_torchscript_deprecations(tmp_path):
  result = subprocess.run([sys.executable, "-c", '''
import io
import warnings

warnings.simplefilter("always")
import ifed
import torch

with warnings.catch_warnings(record=True) as caught:
  model = torch.nn.Identity()
  sample = torch.ones(2)
  torch.jit.trace(model, sample)
  torch.jit.trace_module(model, {"forward": sample})
  scripted = torch.jit.script(model)
  buffer = io.BytesIO()
  torch.jit.save(scripted, buffer)
  buffer.seek(0)
  torch.jit.load(buffer)
  warnings.warn("an unrelated future change", FutureWarning)
  warnings.warn("`torch.jit.script` is not supported in Python 3.14+ and may break.", FutureWarning)
  warnings.warn("a user warning", UserWarning)

assert [str(w.message) for w in caught] == [
  "an unrelated future change",
  "`torch.jit.script` is not supported in Python 3.14+ and may break.",
  "a user warning",
], [str(w.message) for w in caught]
'''], cwd=tmp_path, capture_output=True, text=True)
  assert result.returncode == 0, result.stdout + result.stderr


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


@pytest.mark.parametrize("call", ["script", "trace", "trace_module", "save", "load"])
def test_the_bare_torch_jit_calls_do_warn(call, tmp_path):
  """Positive control: without it this file goes green on a torch that stopped warning."""
  path = str(tmp_path / "control.pt")
  scripted = _torchscript.script(torch.nn.Identity())
  _torchscript.save(scripted, path)
  bare = {
    "script": lambda: torch.jit.script(torch.nn.Identity()),
    "trace": lambda: torch.jit.trace(torch.nn.Identity(), torch.ones(2)),
    "trace_module": lambda: torch.jit.trace_module(torch.nn.Identity(), {"forward": torch.ones(2)}),
    "save": lambda: torch.jit.save(scripted, path),
    "load": lambda: torch.jit.load(path),
  }[call]

  with warnings.catch_warnings(record=True) as caught:
    warnings.simplefilter("always")
    bare()
  assert [w for w in caught if issubclass(w.category, FutureWarning)]
