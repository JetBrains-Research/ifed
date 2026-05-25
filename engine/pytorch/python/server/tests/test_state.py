import importlib.util
import os
import sys
from typing import Dict, NamedTuple

import pytest
import torch

from ifed_server.state import (
  _collect_user_named_tuples,
  _is_user_named_tuple,
  _make_wrapper_class,
  _validate_identifier,
)
import ifed_server.state as _state_mod


@pytest.fixture(autouse=True)
def restore_plan_module_state():
  tracked = {
    name: module for name, module in sys.modules.items()
    if name == "plan" or name.startswith("_ifed_test_")
  }
  plan_dir = _state_mod._plan_dir
  yield
  for name in list(sys.modules):
    if name == "plan" or name.startswith("_ifed_test_"):
      if name not in tracked:
        sys.modules.pop(name, None)
  for name, module in tracked.items():
    sys.modules[name] = module
  _state_mod._plan_dir = plan_dir


# ---------------------------------------------------------------------------
# _validate_identifier
# ---------------------------------------------------------------------------

def test_validate_identifier_simple_name_passes():
  _validate_identifier("MyState")


def test_validate_identifier_underscore_prefix_passes():
  _validate_identifier("_my_state")


def test_validate_identifier_alphanumeric_passes():
  _validate_identifier("State123")


def test_validate_identifier_empty_string_raises():
  with pytest.raises(ValueError):
    _validate_identifier("")


def test_validate_identifier_with_spaces_raises():
  with pytest.raises(ValueError):
    _validate_identifier("my state")


def test_validate_identifier_expression_raises():
  with pytest.raises(ValueError):
    _validate_identifier("1+1")


def test_validate_identifier_leading_digit_raises():
  with pytest.raises(ValueError):
    _validate_identifier("1state")


def test_validate_identifier_dotted_name_raises():
  with pytest.raises(ValueError):
    _validate_identifier("my.state")


def test_validate_identifier_non_string_raises():
  with pytest.raises(ValueError):
    _validate_identifier(None)


# ---------------------------------------------------------------------------
# _is_user_named_tuple
# ---------------------------------------------------------------------------

def _build_module(source: str, tmp_path, filename="plan.py"):
  plan_file = tmp_path / filename
  plan_file.write_text(source)
  mod_name = plan_file.stem
  spec = importlib.util.spec_from_file_location(mod_name, str(plan_file))
  mod = importlib.util.module_from_spec(spec)
  sys.modules[mod_name] = mod
  spec.loader.exec_module(mod)
  return mod


def test_is_user_named_tuple_plan_named_tuple_returns_true(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class AgentState(NamedTuple):\n  x: torch.Tensor\n",
    tmp_path,
  )
  _state_mod._plan_dir = str(tmp_path)
  assert _is_user_named_tuple(mod.AgentState) is True


def test_is_user_named_tuple_dot_record_qualname_returns_false(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class Dataset:\n"
    "  class Record(NamedTuple):\n    x: torch.Tensor\n",
    tmp_path,
  )
  _state_mod._plan_dir = str(tmp_path)
  assert _is_user_named_tuple(mod.Dataset.Record) is False


def test_is_user_named_tuple_regular_class_returns_false():
  class Ordinary:
    pass
  assert _is_user_named_tuple(Ordinary) is False


def test_is_user_named_tuple_tuple_itself_returns_false():
  assert _is_user_named_tuple(tuple) is False


def test_is_user_named_tuple_different_dir_returns_false(tmp_path):
  other_dir = tmp_path / "other"
  other_dir.mkdir()
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class SomeState(NamedTuple):\n  x: torch.Tensor\n",
    other_dir,
  )
  _state_mod._plan_dir = str(tmp_path / "plan_dir")
  assert _is_user_named_tuple(mod.SomeState) is False


def test_is_user_named_tuple_non_type_returns_false():
  assert _is_user_named_tuple(42) is False


def test_is_user_named_tuple_plain_tuple_instance_returns_false():
  assert _is_user_named_tuple((1, 2)) is False


# ---------------------------------------------------------------------------
# _collect_user_named_tuples
# ---------------------------------------------------------------------------

def test_collect_user_named_tuples_returns_only_plan_named_tuples(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class A(NamedTuple):\n  x: torch.Tensor\n"
    "class B(NamedTuple):\n  y: torch.Tensor\n"
    "not_a_tuple = 'hello'\n",
    tmp_path,
  )
  _state_mod._plan_dir = str(tmp_path)
  result = _collect_user_named_tuples(mod)
  assert set(result) == {mod.A, mod.B}


def test_collect_user_named_tuples_empty_module_returns_empty(tmp_path):
  mod = _build_module("x = 1\n", tmp_path)
  _state_mod._plan_dir = str(tmp_path)
  result = _collect_user_named_tuples(mod)
  assert result == []


def test_collect_user_named_tuples_excludes_foreign_dir(tmp_path):
  other_dir = tmp_path / "other"
  other_dir.mkdir()
  plan_dir = tmp_path / "plan_dir"
  plan_dir.mkdir()
  mod = _build_module(
    "from typing import NamedTuple\nclass Foreign(NamedTuple):\n  z: int\n",
    other_dir,
  )
  plan_mod = _build_module("x = 1\n", plan_dir, "plan.py")
  _state_mod._plan_dir = str(plan_dir)
  result = _collect_user_named_tuples(plan_mod)
  assert result == []


def test_collect_user_named_tuples_no_duplicates_when_attr_aliased(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class A(NamedTuple):\n  x: torch.Tensor\n"
    "A_alias = A\n",
    tmp_path,
  )
  _state_mod._plan_dir = str(tmp_path)
  result = _collect_user_named_tuples(mod)
  assert result.count(mod.A) == 1


def test_collect_user_named_tuples_single_class_returned(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class S(NamedTuple):\n  v: torch.Tensor\n",
    tmp_path,
  )
  _state_mod._plan_dir = str(tmp_path)
  result = _collect_user_named_tuples(mod)
  assert result == [mod.S]


def test_collect_user_named_tuples_topological_dep_before_dependent(tmp_path):
  mod = _build_module(
    "import torch\nfrom typing import NamedTuple\n"
    "class Dep(NamedTuple):\n  w: torch.Tensor\n"
    "class Dependent(NamedTuple):\n  dep: Dep\n",
    tmp_path,
  )
  _state_mod._plan_dir = str(tmp_path)
  result = _collect_user_named_tuples(mod)
  assert result.index(mod.Dep) < result.index(mod.Dependent)


# ---------------------------------------------------------------------------
# _make_wrapper_class
# ---------------------------------------------------------------------------

def _build_plan_module_from_source(source: str, tmp_path):
  plan_file = tmp_path / "plan.py"
  plan_file.write_text(source)
  mod_name = f"_ifed_test_{hash(str(plan_file)) & 0xFFFFFFFF:08x}"
  spec = importlib.util.spec_from_file_location(mod_name, str(plan_file))
  plan = importlib.util.module_from_spec(spec)
  sys.modules[mod_name] = plan
  spec.loader.exec_module(plan)
  return plan


def test_make_wrapper_class_raises_for_non_named_tuple(tmp_path):
  plan = _build_plan_module_from_source(
    "class NotATuple:\n  pass\n", tmp_path,
  )
  with pytest.raises(ValueError):
    _make_wrapper_class(plan.NotATuple, plan)


def test_make_wrapper_class_returns_instantiable_class(tmp_path):
  plan = _build_plan_module_from_source("""
import torch
from typing import Dict, NamedTuple

class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
""", tmp_path)

  wrapper_cls = _make_wrapper_class(plan.AgentState, plan)
  instance = wrapper_cls(plan.AgentState(params={}))
  assert instance is not None



def test_make_wrapper_class_raises_for_invalid_identifier():
  with pytest.raises(ValueError):
    _validate_identifier("bad name!")


# --- State save/load with custom methods ---

from ifed_compiler.plan import _validate_state_serialization


def test_save_without_load_raises():
  class S(NamedTuple):
    value: int
    def save(self, file): pass
  with pytest.raises(ValueError, match="not load"):
    _validate_state_serialization(S)


def test_load_without_save_raises():
  class S(NamedTuple):
    value: int
    @classmethod
    def load(cls, file): pass
  with pytest.raises(ValueError, match="not save"):
    _validate_state_serialization(S)


def test_custom_save_on_state(tmp_path):
  class S(NamedTuple):
    value: int
    def save(self, file):
      file.write(str(self.value))

  s = S(value=42)
  path = str(tmp_path / "state.txt")
  with open(path, "w") as f:
    s.save(f)
  with open(path) as f:
    assert f.read() == "42"


def test_custom_load_on_state(tmp_path):
  class S(NamedTuple):
    value: int
    @classmethod
    def load(cls, file) -> "S":
      return cls(value=int(file.read()))

  path = str(tmp_path / "state.txt")
  with open(path, "w") as f:
    f.write("99")
  with open(path) as f:
    loaded = S.load(f)
  assert loaded.value == 99


def test_custom_save_load_roundtrip(tmp_path):
  class S(NamedTuple):
    value: int
    def save(self, file):
      file.write(str(self.value))
    @classmethod
    def load(cls, file) -> "S":
      return cls(value=int(file.read()))

  s = S(value=7)
  path = str(tmp_path / "state.txt")
  with open(path, "w") as f:
    s.save(f)
  with open(path) as f:
    loaded = S.load(f)
  assert loaded.value == 7
