import sys
import types
from typing import Dict, NamedTuple

import pytest
import torch

from ifed_server._state import (
  _collect_user_named_tuples,
  _is_user_named_tuple,
  _make_wrapper_class,
  _validate_identifier,
)

_jit_unsupported = sys.version_info >= (3, 14)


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

def _make_plan_named_tuple(name, fields, qualname=None):
  cls = NamedTuple(name, [(f, torch.Tensor) for f in fields])
  cls.__module__ = "plan"
  if qualname is not None:
    cls.__qualname__ = qualname
  return cls


def test_is_user_named_tuple_plan_named_tuple_returns_true():
  cls = _make_plan_named_tuple("AgentState", ["x"])
  assert _is_user_named_tuple(cls) is True


def test_is_user_named_tuple_dot_record_qualname_returns_false():
  cls = _make_plan_named_tuple("Record", ["x"], qualname="Dataset.Record")
  assert _is_user_named_tuple(cls) is False


def test_is_user_named_tuple_regular_class_returns_false():
  class Ordinary:
    pass
  assert _is_user_named_tuple(Ordinary) is False


def test_is_user_named_tuple_tuple_itself_returns_false():
  assert _is_user_named_tuple(tuple) is False


def test_is_user_named_tuple_different_module_returns_false():
  cls = NamedTuple("SomeState", [("x", torch.Tensor)])
  cls.__module__ = "not_plan"
  assert _is_user_named_tuple(cls) is False


def test_is_user_named_tuple_non_type_returns_false():
  assert _is_user_named_tuple(42) is False


def test_is_user_named_tuple_plain_tuple_instance_returns_false():
  assert _is_user_named_tuple((1, 2)) is False


# ---------------------------------------------------------------------------
# _collect_user_named_tuples
# ---------------------------------------------------------------------------

def test_collect_user_named_tuples_returns_only_plan_named_tuples():
  A = _make_plan_named_tuple("A", ["x"])
  B = _make_plan_named_tuple("B", ["y"])

  plan = types.ModuleType("plan")
  plan.A = A
  plan.B = B
  plan.not_a_tuple = "hello"

  result = _collect_user_named_tuples(plan)
  assert set(result) == {A, B}


def test_collect_user_named_tuples_empty_module_returns_empty():
  plan = types.ModuleType("plan")
  assert _collect_user_named_tuples(plan) == []


def test_collect_user_named_tuples_excludes_non_plan_named_tuples():
  Foreign = NamedTuple("Foreign", [("z", int)])
  Foreign.__module__ = "other"

  plan = types.ModuleType("plan")
  plan.Foreign = Foreign

  assert _collect_user_named_tuples(plan) == []


def test_collect_user_named_tuples_no_duplicates_when_attr_aliased():
  A = _make_plan_named_tuple("A", ["x"])

  plan = types.ModuleType("plan")
  plan.A = A
  plan.A_alias = A

  result = _collect_user_named_tuples(plan)
  assert result.count(A) == 1


def test_collect_user_named_tuples_single_class_returned():
  S = _make_plan_named_tuple("S", ["v"])

  plan = types.ModuleType("plan")
  plan.S = S

  result = _collect_user_named_tuples(plan)
  assert result == [S]


def test_collect_user_named_tuples_topological_dep_before_dependent():
  # Dep is a field type of Dependent — Dep must appear first.
  Dep = _make_plan_named_tuple("Dep", ["w"])

  class Dependent(NamedTuple):
    dep: Dep
  Dependent.__module__ = "plan"

  plan = types.ModuleType("plan")
  plan.Dep = Dep
  plan.Dependent = Dependent

  result = _collect_user_named_tuples(plan)
  assert result.index(Dep) < result.index(Dependent)


# ---------------------------------------------------------------------------
# _make_wrapper_class
# ---------------------------------------------------------------------------

def _build_plan_module_with(cls):
  plan = types.ModuleType("plan")
  plan.__file__ = None
  setattr(plan, cls.__name__, cls)
  return plan


def test_make_wrapper_class_raises_for_non_named_tuple():
  class NotATuple:
    pass
  NotATuple.__module__ = "plan"

  plan = _build_plan_module_with(NotATuple)

  with pytest.raises(ValueError):
    _make_wrapper_class(NotATuple, plan)


def test_make_wrapper_class_returns_instantiable_class():
  AgentState = _make_plan_named_tuple("AgentState", [])

  # AgentState with no fields — params is an empty dict
  class AgentStateWithDict(NamedTuple):
    params: Dict[str, torch.Tensor]
  AgentStateWithDict.__module__ = "plan"

  plan = _build_plan_module_with(AgentStateWithDict)
  wrapper_cls = _make_wrapper_class(AgentStateWithDict, plan)

  instance = wrapper_cls(AgentStateWithDict(params={}))
  assert instance is not None


@pytest.mark.skipif(_jit_unsupported, reason="torch.jit.script unsupported on Python 3.14+")
def test_make_wrapper_class_can_be_torch_jit_scripted():
  class SimpleState(NamedTuple):
    params: Dict[str, torch.Tensor]
  SimpleState.__module__ = "plan"

  plan = _build_plan_module_with(SimpleState)
  wrapper_cls = _make_wrapper_class(SimpleState, plan)

  state = SimpleState(params={"w": torch.tensor([1.0, 2.0])})
  scripted = torch.jit.script(wrapper_cls(state))
  assert scripted is not None


@pytest.mark.skipif(_jit_unsupported, reason="torch.jit.script unsupported on Python 3.14+")
def test_make_wrapper_class_scripted_get_state_returns_correct_value():
  class VecState(NamedTuple):
    params: Dict[str, torch.Tensor]
  VecState.__module__ = "plan"

  plan = _build_plan_module_with(VecState)
  wrapper_cls = _make_wrapper_class(VecState, plan)

  weight = torch.tensor([3.0, 4.0])
  state = VecState(params={"w": weight})
  scripted = torch.jit.script(wrapper_cls(state))
  recovered = scripted.get_state()
  assert torch.equal(recovered.params["w"], weight)


def test_make_wrapper_class_raises_for_invalid_identifier():
  with pytest.raises(ValueError):
    _validate_identifier("bad name!")
