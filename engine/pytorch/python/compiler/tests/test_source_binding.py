"""source() dataset parameters must be emitted in the order the agent binds them.

The agent loads config.json `datasets` into a std::map and passes source() its
arguments positionally, so the emitted parameter order has to be sorted by
dataset class name.
"""

import json
import os
import re
import tempfile

import libcst
import pytest
import torch

from ifed_compiler import compile_plan
from ifed_compiler.plan import _inspect_source
from ifed_compiler.rewriter import PlanRewriter
from ifed_compiler.symbols import DatasetSymbol, MethodSymbols

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
PLAN = os.path.join(FIXTURES, "multi_dataset_plan.py")

DATASET_ANN = "torch.classes.ifed.Dataset"


@pytest.fixture(scope="module")
def compiled():
  tmp = tempfile.mkdtemp(prefix="ifed-source-binding-")
  compile_plan(PLAN, output_dir=tmp)
  return tmp


def _agent_config(compiled):
  with open(os.path.join(compiled, "agent", "config.json")) as f:
    return json.load(f)


def _emitted_source_signature(compiled):
  with open(os.path.join(compiled, "work", "multi_dataset_plan.py")) as f:
    src = f.read()
  match = re.search(r"def source\(self.*?\) ->", src, re.S)
  assert match, "emitted plan has no source() definition"
  return re.sub(r"\s+", " ", match.group(0))


def _emitted_param_order(compiled):
  return re.findall(
    r"(\w+): " + re.escape(DATASET_ANN), _emitted_source_signature(compiled)
  )


def _declared_classes():
  import sys
  sys.path.insert(0, FIXTURES)
  try:
    import multi_dataset_plan
    return {p: c for p, c, _ in _inspect_source(multi_dataset_plan.MultiInputModel)}
  finally:
    sys.path.remove(FIXTURES)


def test_fixture_signature_order_differs_from_sorted_order():
  declared = list(_declared_classes().values())
  assert declared != sorted(declared), (
    "fixture no longer exercises reordering; declare source() params so that "
    "signature order differs from sorted-by-class-name order"
  )


def test_emitted_param_order_matches_agent_binding_order(compiled):
  param_to_class = _declared_classes()
  agent_order = sorted(_agent_config(compiled)["datasets"].keys())
  emitted = _emitted_param_order(compiled)
  assert [param_to_class[p] for p in emitted] == agent_order


def test_config_datasets_emitted_in_sorted_order(compiled):
  keys = list(_agent_config(compiled)["datasets"].keys())
  assert keys == sorted(keys)


def test_reorder_preserves_field_access_binding(compiled):
  with open(os.path.join(compiled, "work", "multi_dataset_plan.py")) as f:
    src = f.read()
  assert 'iris.get_float("sepal_length")' in src
  assert 'iris.get_integer("species")' in src
  assert 'counts.get_integer("count")' in src


def test_model_pt_source_accepts_both_datasets(compiled):
  model = torch.jit.load(os.path.join(compiled, "agent", "model.pt"))
  args = model.source.schema.arguments[1:]
  assert len(args) == len(_declared_classes())
  assert all(str(a.type) == "__torch__.torch.classes.ifed.Dataset" for a in args)


def test_duplicate_dataset_class_rejected():
  from ifed import Dataset, Integer

  class Dup(Dataset):
    count = Integer()

  class Model:
    def source(self, a: Dup, b: Dup):
      ...

  with pytest.raises(ValueError, match=r"'a' and 'b' are both annotated Dup"):
    _inspect_source(Model)


def test_single_dataset_param_is_not_reordered():
  emitted = _rewrite_source(
    "class M:\n  def source(self, only: Iris) -> None:\n    pass\n",
    model_class_name="M",
    datasets={"only": DatasetSymbol(field_types={}, class_name="Iris")},
  )
  assert "def source(self, only: " + DATASET_ANN in emitted


def test_source_outside_model_class_is_not_reordered():
  datasets = {
    "iris": DatasetSymbol(field_types={}, class_name="Iris"),
    "counts": DatasetSymbol(field_types={}, class_name="Counts"),
  }
  code = "class Other:\n  def source(self, iris: Iris, counts: Counts) -> None:\n    pass\n"
  emitted = _rewrite_source(code, model_class_name="TheModel", datasets=datasets)
  assert re.findall(r"(\w+): " + re.escape(DATASET_ANN), emitted) == ["iris", "counts"]

  emitted = _rewrite_source(code, model_class_name="Other", datasets=datasets)
  assert re.findall(r"(\w+): " + re.escape(DATASET_ANN), emitted) == ["counts", "iris"]


def _rewrite_source(code, *, model_class_name, datasets):
  tree = libcst.parse_module(code)
  rewriter = PlanRewriter(
    erased_params={},
    erased_returns={},
    constants={},
    const_types={},
    qualifiers=set(),
    macros={},
    macro_bare=set(),
    method_symbols={
      "source": MethodSymbols(datasets=datasets, dataclasses={}, return_dataclass=None)
    },
    model_class_name=model_class_name,
  )
  return tree.visit(rewriter).code
