import json
import os
import tempfile

import pytest
import torch

from ifed.compiler import compile_plan

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
PLAN = os.path.join(FIXTURES, "canon_plan.py")


@pytest.fixture(scope="module")
def compiled():
  tmp = tempfile.mkdtemp(prefix="ifed-canon-")
  compile_plan(PLAN, output_dir=tmp)
  return tmp


def test_config_json_matches(compiled):
  with open(os.path.join(compiled, "agent", "config.json")) as f:
    actual = json.load(f)
  with open(os.path.join(FIXTURES, "canon_config.json")) as f:
    expected = json.load(f)
  diagnostics = actual.pop("diagnostics")
  assert diagnostics["locations"]
  assert {location["file"] for location in diagnostics["locations"].values()} == {"canon_plan.py"}
  assert actual == expected


def test_model_pt_loads_and_has_expected_methods(compiled):
  model = torch.jit.load(os.path.join(compiled, "agent", "model.pt"))
  for method in ["forward", "loss", "load", "dump", "source"]:
    assert hasattr(model, method), f"model.pt missing method: {method}"
