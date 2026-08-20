"""source() dataset parameters must be emitted in the order the agent binds them.

The agent loads config.json `datasets` into a std::map and passes source() its
arguments positionally, so the emitted parameter order has to be sorted by
dataset class name.
"""

import json
import os
import re
import sys
import tempfile

import pytest
import torch

from ifed.compiler import compile_plan
from ifed.compiler.plan import _inspect_source

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
PLAN = os.path.join(FIXTURES, "multi_dataset_plan.py")


@pytest.fixture(scope="module")
def compiled():
  out = tempfile.mkdtemp(prefix="ifed-source-binding-")
  compile_plan(PLAN, output_dir=out)
  return out


def _declared_classes():
  sys.path.insert(0, FIXTURES)
  try:
    import multi_dataset_plan

    return {p: c for p, c, _ in _inspect_source(multi_dataset_plan.MultiInputModel)}
  finally:
    sys.path.remove(FIXTURES)


def _agent_config(compiled):
  with open(os.path.join(compiled, "agent", "config.json")) as f:
    return json.load(f)


def _entry_param_names(compiled):
  model = torch.jit.load(os.path.join(compiled, "agent", "model.pt"))
  return [a.name for a in model.source_entry.schema.arguments[1:]]


def test_fixture_signature_order_differs_from_sorted_order():
  declared = list(_declared_classes().values())
  assert declared != sorted(declared), (
    "fixture no longer exercises reordering; declare source() params so that "
    "signature order differs from sorted-by-class-name order"
  )


def test_emitted_param_order_matches_agent_binding_order(compiled):
  param_to_class = _declared_classes()
  agent_order = sorted(_agent_config(compiled)["datasets"].keys())
  assert [param_to_class[p] for p in _entry_param_names(compiled)] == agent_order


def test_config_datasets_emitted_in_sorted_order(compiled):
  keys = list(_agent_config(compiled)["datasets"].keys())
  assert keys == sorted(keys)


def test_source_entry_takes_one_raw_handle_per_dataset(compiled):
  model = torch.jit.load(os.path.join(compiled, "agent", "model.pt"))
  args = model.source_entry.schema.arguments[1:]
  assert len(args) == len(_declared_classes())
  assert all(str(a.type) == "__torch__.torch.classes.ifed.Dataset" for a in args)


def test_reordering_does_not_misbind_the_call(compiled):
  """The entry is sorted; the call into source() is not. Each handle must still reach
  the view of its own class, in the order source() declares them."""
  model = torch.jit.load(os.path.join(compiled, "agent", "model.pt"))
  src = model.source_entry.code
  declared = _declared_classes()

  temp_of_param = {}
  for param, cls in declared.items():
    m = re.search(
      rf"_(\d+) = [^\n]*\.{cls}\.__new__[^\n]*\n\s*_\d+ = \(_\1\)\.__init__\({param},",
      src,
    )
    assert m, f"{param} is not wrapped by its own {cls} view:\n{src}"
    temp_of_param[f"_{m.group(1)}"] = param

  call = re.search(r"\(self\)\.source\(([^)]*)\)", src)
  assert call, src
  passed = [temp_of_param[t.strip()] for t in call.group(1).split(",") if t.strip()]
  assert passed == list(declared), (
    f"source() received {passed} but declares {list(declared)}"
  )
