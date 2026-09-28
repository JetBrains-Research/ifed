from pathlib import Path

import pytest
import torch

from ifed import _torchscript
from ifed.compiler import compile_plan


@pytest.fixture(scope="module")
def diagnostic_model(tmp_path_factory):
  plan = Path(__file__).resolve().parents[2] / "diag-task" / "plan.py"
  output = tmp_path_factory.mktemp("agent-diagnostic")
  compile_plan(str(plan), output_dir=str(output))
  return output / "agent" / "model.pt"


@pytest.mark.parametrize("weight,bias", [
  (1.0, 0.0),
  (1.5, 0.02),
  (1.02, 0.5),
  (float("nan"), 0.02),
  (1.02, float("nan")),
  (float("inf"), 0.02),
  (1.02, float("-inf")),
])
def test_scripted_diagnostic_rejects_missing_or_invalid_training(diagnostic_model, weight, bias):
  model = _torchscript.load(str(diagnostic_model))
  with torch.no_grad():
    model.w.fill_(weight)
    model.b.fill_(bias)
  with pytest.raises(torch.jit.Error, match="PyTorch diagnostic: unexpected"):
    model.dump()
