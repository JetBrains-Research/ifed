import os
from pathlib import Path
import subprocess
import sys
import textwrap

import pytest


PRELUDE = """
import torch
from typing import List
from ifed._torchscript import script
"""


def run_script(tmp_path, source):
  path = tmp_path / "plan.py"
  path.write_text(textwrap.dedent(source))
  env = dict(os.environ)
  paths = [str(Path(__file__).parents[1] / "src"), str(Path(__file__).parent / "fixtures/libplan")]
  if env.get("PYTHONPATH"):
    paths.append(env["PYTHONPATH"])
  env["PYTHONPATH"] = os.pathsep.join(paths)
  return subprocess.run([sys.executable, str(path)], env=env, text=True, capture_output=True, timeout=60)


@pytest.mark.parametrize("source, name", [
  pytest.param("""
def bad(x: torch.Tensor) -> list:
  return [x]
script(obj=bad)
""", 'bad', id='bare-list'),
  pytest.param("""
BareList = list
def bad(x: torch.Tensor) -> BareList:
  return [x]
script(bad)
""", 'bad', id='aliased-list'),
  pytest.param("""
def bad(x: torch.Tensor) -> List:
  return [x]
script(bad)
""", 'bad', id='bare-typing-list'),
  pytest.param("""
class Model(torch.nn.Module):
  def forward(self, x: torch.Tensor) -> list:
    return [x]
script(Model())
""", 'Model.forward', id='forward'),
  pytest.param("""
class Model(torch.nn.Module):
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x
  @torch.jit.export
  def bad(self, x: torch.Tensor) -> list:
    return [x]
script(Model())
""", 'Model.bad', id='exported-method'),
  pytest.param("""
class Base(torch.nn.Module):
  def forward(self, x: torch.Tensor) -> list:
    return [x]
class Model(Base):
  pass
script(Model())
""", 'Base.forward', id='inherited-method'),
  pytest.param("""
def bad(x: torch.Tensor) -> list:
  return [x]
def forward(x: torch.Tensor) -> torch.Tensor:
  return bad(x)[0]
script(forward)
""", 'bad', id='global-helper'),
  pytest.param("""
class Child(torch.nn.Module):
  def forward(self, x: torch.Tensor) -> list:
    return [x]
class Model(torch.nn.Module):
  def __init__(self):
    super().__init__()
    self.child = Child()
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.child(x)[0]
script(Model())
""", 'Child.forward', id='child-module'),
])
def test_untyped_list_returns_fail_without_crashing(tmp_path, source, name):
  result = run_script(tmp_path, PRELUDE + source)
  assert result.returncode == 1, result.stderr
  assert f"{name}() has an unparameterized list return annotation" in result.stderr
  assert "typing.List[torch.Tensor]" in result.stderr


def test_future_annotation_fails_without_crashing(tmp_path):
  result = run_script(tmp_path, "from __future__ import annotations\n" + PRELUDE + """
def bad(x: torch.Tensor) -> list:
  return [x]
script(bad)
""")
  assert result.returncode == 1, result.stderr
  assert "bad() has an unparameterized list return annotation" in result.stderr


def test_module_qualified_helper_is_checked(tmp_path):
  (tmp_path / "helpers.py").write_text("import torch\ndef bad(x: torch.Tensor) -> list:\n  return [x]\n")
  result = run_script(tmp_path, PRELUDE + """
import helpers
def forward(x: torch.Tensor) -> torch.Tensor:
  return helpers.bad(x)[0]
script(forward)
""")
  assert result.returncode == 1, result.stderr
  assert "bad() has an unparameterized list return annotation" in result.stderr


def test_reachable_private_method_is_checked(tmp_path):
  result = run_script(tmp_path, PRELUDE + """
class Model(torch.nn.Module):
  def _bad(self, x: torch.Tensor) -> list:
    return [x]
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self._bad(x)[0]
script(Model())
""")
  assert result.returncode == 1, result.stderr
  assert "Model._bad() has an unparameterized list return annotation" in result.stderr


def test_unused_python_method_does_not_block_scripting(tmp_path):
  result = run_script(tmp_path, PRELUDE + """
class Model(torch.nn.Module):
  def python_only(self, x) -> list:
    return [x]
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x
assert script(Model())(torch.tensor(3.0)).item() == 3.0
""")
  assert result.returncode == 0, result.stderr


def test_property_getter_is_checked(tmp_path):
  result = run_script(tmp_path, PRELUDE + """
class Model(torch.nn.Module):
  @property
  def bad(self) -> list:
    return [torch.ones(1)]
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x
script(Model())
""")
  assert result.returncode == 1, result.stderr
  assert "Model.bad() has an unparameterized list return annotation" in result.stderr


def test_shared_parent_forward_checks_each_child_override(tmp_path):
  result = run_script(tmp_path, PRELUDE + """
class Base(torch.nn.Module):
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.values(x)[0]
class Good(Base):
  def values(self, x: torch.Tensor) -> List[torch.Tensor]:
    return [x]
class Bad(Base):
  def values(self, x: torch.Tensor) -> list:
    return [x]
class Model(torch.nn.Module):
  def __init__(self):
    super().__init__()
    self.good = Good()
    self.bad = Bad()
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.good(x) + self.bad(x)
script(Model())
""")
  assert result.returncode == 1, result.stderr
  assert "Bad.values() has an unparameterized list return annotation" in result.stderr


@pytest.mark.parametrize("annotation", ["list[torch.Tensor]", "List[torch.Tensor]"])
def test_typed_list_returns_still_script_and_execute(tmp_path, annotation):
  result = run_script(tmp_path, PRELUDE + f"""
def forward(x: torch.Tensor) -> {annotation}:
  return [x]
result = script(forward)(torch.tensor([3.0]))
assert len(result) == 1 and torch.equal(result[0], torch.tensor([3.0]))
""")
  assert result.returncode == 0, result.stderr


def test_ignored_method_does_not_block_scripting(tmp_path):
  result = run_script(tmp_path, PRELUDE + """
class Model(torch.nn.Module):
  @torch.jit.ignore
  def python_only(self, x) -> list:
    return [x]
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x
assert script(Model())(torch.tensor(3.0)).item() == 3.0
""")
  assert result.returncode == 0, result.stderr


def test_python_constructor_helper_does_not_block_scripting(tmp_path):
  result = run_script(tmp_path, PRELUDE + """
def initial_values() -> list:
  return [3.0]
class Model(torch.nn.Module):
  def __init__(self):
    super().__init__()
    self.value = initial_values()[0]
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x * self.value
assert script(Model())(torch.tensor(2.0)).item() == 6.0
""")
  assert result.returncode == 0, result.stderr


def test_overridden_parent_method_does_not_block_scripting(tmp_path):
  result = run_script(tmp_path, PRELUDE + """
class Base(torch.nn.Module):
  def forward(self, x: torch.Tensor) -> list:
    return [x]
class Model(Base):
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x
assert script(Model())(torch.tensor(2.0)).item() == 2.0
""")
  assert result.returncode == 0, result.stderr


def test_compiler_reports_model_method_instead_of_process_crash(tmp_path):
  result = run_script(tmp_path, PRELUDE + f"""
from mylib import Tiny
from ifed.compiler import Compiler
class BadModel(Tiny):
  def bad(self, x: torch.Tensor) -> list:
    return [x]
Compiler(output_dir={str(tmp_path / 'compiled')!r}).compile(model=BadModel)
""")
  assert result.returncode == 1, result.stderr
  assert "BadModel.bad() has an unparameterized list return annotation" in result.stderr
