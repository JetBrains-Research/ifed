"""Covers the generated Dataset view, the param-op builtins and EvalContext flags.

These replace the old PlanRewriter / enum-folding tests: field access, the
load_params / dump_params macros and stage constants are no longer produced by
rewriting source, so they are asserted on the compiled artifact instead.
"""

from typing import Dict, Optional

import pytest
import torch
import torch.nn as nn

import ifed
from ifed import Boolean, Categorical, Dataset, EvalContext, Float, Integer, String
from ifed import dump_params, load_params


class Mixed(Dataset):
  f = Float()
  i = Integer()
  b = Boolean()
  s = String()
  c = Categorical()


def test_subclass_becomes_marked_view_keeping_schema():
  assert Mixed._ifed_dataset is True
  assert [(x.name, x.dtype) for x in Mixed.schema] == [
    ("f", "float32"), ("i", "int64"), ("b", "bool"), ("s", "string"), ("c", "categorical"),
  ]


def test_each_field_becomes_a_property():
  for name in ("f", "i", "b", "s", "c"):
    assert isinstance(getattr(Mixed, name), property)


@pytest.mark.parametrize("replacement", [
  pytest.param(Float(2, bits=64), id="float-width"),
  pytest.param(Integer(2), id="dtype"),
  pytest.param(Float(9), id="shape"),
  pytest.param(Float(1, 2), id="rank"),
  pytest.param(Float(2, tags=["feature"]), id="tags"),
])
def test_redeclaring_dataset_preserves_the_original_schema(replacement):
  from ifed.compiler.plan import _extract_dataset_schema

  original = type("Redefined", (Dataset,), {"x": Float(2)})
  schema = original.schema
  redefined = type("Redefined", (Dataset,), {"x": replacement})

  assert redefined is not original
  assert redefined.__module__ != original.__module__
  assert original.schema is schema
  assert original.schema[0].dtype == "float32"
  assert original.schema[0].shape == (2,)
  assert original.schema[0].bits == 32
  assert original.schema[0].tags == []
  assert redefined.schema[0] is replacement
  assert _extract_dataset_schema(original) == [
    {"name": "x", "type": "float32", "shape": [2]},
  ]


def test_identical_declarations_reuse_the_class_without_replacing_its_schema():
  first = type("Repeated", (Dataset,), {"x": Float(2, tags=["feature"])})
  schema = first.schema
  second = type("Repeated", (Dataset,), {"x": Float(2, tags=["feature"])})

  assert second is first
  assert second.schema is schema


def test_field_order_is_part_of_dataset_identity():
  first = type("Ordered", (Dataset,), {"x": Float(), "y": Float()})
  second = type("Ordered", (Dataset,), {"y": Float(), "x": Float()})

  assert second is not first
  assert [field.name for field in first.schema] == ["x", "y"]
  assert [field.name for field in second.schema] == ["y", "x"]


def test_field_accessor_matches_dtype():
  from ifed import _viewgen

  src = _viewgen.render("D", [("f", "float32"), ("i", "int64"), ("b", "bool"),
                              ("s", "string"), ("c", "categorical")])
  assert 'self._h.get_float("f")' in src
  assert 'self._h.get_integer("i")' in src
  assert 'self._h.get_boolean("b")' in src
  assert 'self._h.get_string("s")' in src
  assert 'self._h.get_categorical("c")' in src


def test_row_preserving_methods_return_the_view_type():
  from ifed import _viewgen

  src = _viewgen.render("D", [("f", "float32")])
  for meth in ("filter", "select", "join", "join_on"):
    assert f"def {meth}(self" in src
    assert f"-> 'D':" in src
  assert "return D(self._h.filter(mask))" in src


def test_metaclass_without_dataset_base_is_rejected():
  from ifed.types import _DatasetMeta

  with pytest.raises(TypeError, match="without inheriting ifed.Dataset"):
    class Bad(metaclass=_DatasetMeta):
      x = Float()


def test_dataset_subclassing_is_rejected():
  with pytest.raises(TypeError, match="cannot be extended"):
    class Extended(Mixed):
      pass


class _Model(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc = nn.Linear(1, 2)

  @torch.jit.export
  def source(self, data: Mixed) -> Dict[str, torch.Tensor]:
    kept = data.filter(data.b.tensor())
    return {"f": kept.f.tensor(), "i": kept.i.tensor()}

  @torch.jit.export
  def load(self, params: Optional[Dict[str, torch.Tensor]]) -> None:
    load_params(params)

  @torch.jit.export
  def dump(self) -> Dict[str, torch.Tensor]:
    return dump_params()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc(data["f"].unsqueeze(1))


@pytest.fixture(scope="module")
def scripted():
  return torch.jit.script(_Model())


def test_dataset_typed_method_scripts_unchanged(scripted):
  assert "_ifed_view_Mixed" in scripted.source.code   # annotated with the generated view
  assert "__f_getter" in scripted.source.code          # field access became a property call
  assert "filter" in scripted.source.code


def test_param_stubs_compile_to_bridge_ops(scripted):
  assert "ops.ifed.load_params" in scripted.load.code
  assert "ops.ifed.dump_params" in scripted.dump.code


def test_param_stubs_stay_uncallable_from_python():
  with pytest.raises(NotImplementedError):
    load_params(None)
  with pytest.raises(NotImplementedError):
    dump_params()


def test_eval_context_exposes_stage_flags():
  assert EvalContext._fields == (
    "stage", "epoch", "is_before_train", "is_after_epoch", "is_after_train",
  )
  ctx = EvalContext(4, -1, False, False, True)
  assert ctx.is_after_train and not ctx.is_before_train


def test_eval_context_flags_default_to_false():
  ctx = EvalContext(0)
  assert (ctx.is_before_train, ctx.is_after_epoch, ctx.is_after_train) == (False, False, False)


def test_stage_flags_are_readable_inside_torchscript():
  class Eval(nn.Module):
    @torch.jit.export
    def check(self, ctx: EvalContext) -> int:
      return 1 if ctx.is_after_train else 0

    def forward(self) -> torch.Tensor:
      return torch.zeros(1)

  s = torch.jit.script(Eval())
  assert s.check(EvalContext(4, -1, False, False, True)) == 1
  assert s.check(EvalContext(1, -1, True, False, False)) == 0
