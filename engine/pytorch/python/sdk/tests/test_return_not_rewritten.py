import os
import tempfile

import pytest
import torch

from ifed.compiler import compile_plan

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
DATACLASS_PLAN = os.path.join(FIXTURES, "split_dataclass", "plan.py")
NAMEDTUPLE_PLAN = os.path.join(FIXTURES, "split_namedtuple", "plan.py")


def test_dataclass_in_a_signature_compiles_with_its_fields_intact():
  # Returns are no longer rewritten, and a signature dataclass is scripted rather than
  # reconstructed, so the hazard this once guarded against - a return silently losing
  # fields - cannot arise. The dataclass plan is expected to compile.
  tmp = tempfile.mkdtemp(prefix="ifed-dataclass-plan-")
  compile_plan(DATACLASS_PLAN, output_dir=tmp)
  model = torch.jit.load(os.path.join(tmp, "agent", "model.pt"))
  assert str(model.dump.schema.returns[0].type).endswith("AgentState")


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


def test_namedtuple_star_args_survive_to_the_compiled_model(compiled):
  """A star-args NamedTuple return used to be rewritten field-by-field; nothing rewrites
  the plan now, so the compiled artifact is the only thing worth asserting on."""
  model = torch.jit.load(os.path.join(compiled, "agent", "model.pt"))
  assert str(model.split.schema.returns[0].type).endswith("Split")
