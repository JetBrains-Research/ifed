import json
import os
import tempfile

import pytest
import torch

from ifed_compiler import compile_plan

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
PLAN = os.path.join(FIXTURES, "canon_plan.py")


@pytest.fixture(scope="module")
def compiled():
  tmp = tempfile.mkdtemp(prefix="ifed-canon-")
  paths = {
    "model.pt": os.path.join(tmp, "model.pt"),
    "model_class.txt": os.path.join(tmp, "model_class.txt"),
    "config.json": os.path.join(tmp, "config.json"),
  }
  compile_plan(PLAN, paths["model.pt"], paths["model_class.txt"],
               extract_config=paths["config.json"])
  return paths


def test_model_class_matches(compiled):
  with open(compiled["model_class.txt"]) as f:
    actual = f.read()
  with open(os.path.join(FIXTURES, "canon_model_class.txt")) as f:
    expected = f.read()
  assert actual == expected


def test_config_json_matches(compiled):
  with open(compiled["config.json"]) as f:
    actual = json.load(f)
  with open(os.path.join(FIXTURES, "canon_config.json")) as f:
    expected = json.load(f)
  assert actual == expected


def test_model_pt_loads_and_has_expected_methods(compiled):
  model = torch.jit.load(compiled["model.pt"])
  for method in ["forward", "loss", "load", "dump"]:
    assert hasattr(model, method), f"model.pt missing method: {method}"
