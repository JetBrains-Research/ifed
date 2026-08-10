import os
import tempfile

import pytest
import torch

from ifed_compiler import compile_plan

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
DATACLASS_PLAN = os.path.join(FIXTURES, "split_dataclass", "plan.py")
NAMEDTUPLE_PLAN = os.path.join(FIXTURES, "split_namedtuple", "plan.py")


def test_dataclass_plan_fails_loudly_and_emits_nothing():
  # TorchScript cannot script a dataclass's generated __init__; what matters is that it
  # raises rather than compiling a return whose fields were dropped.
  tmp = tempfile.mkdtemp(prefix="ifed-dataclass-plan-")
  with pytest.raises(Exception):
    compile_plan(DATACLASS_PLAN, output_dir=tmp)
  assert not os.path.exists(os.path.join(tmp, "agent", "model.pt"))


@pytest.fixture(scope="module")
def compiled():
  tmp = tempfile.mkdtemp(prefix="ifed-namedtuple-split-")
  compile_plan(NAMEDTUPLE_PLAN, output_dir=tmp)
  return tmp


def test_namedtuple_star_args_preserve_both_fields(compiled):
  model = torch.jit.load(os.path.join(compiled, "agent", "model.pt"))
  v = torch.tensor([1.0, 2.0, 3.0])
  result = model.forward({"value": v})
  assert torch.equal(result, v.unsqueeze(1))


def test_namedtuple_return_statement_is_emitted_unrewritten(compiled):
  with open(os.path.join(compiled, "work", "plan.py")) as f:
    src = f.read()
  assert "return Split(*parts)" in src
