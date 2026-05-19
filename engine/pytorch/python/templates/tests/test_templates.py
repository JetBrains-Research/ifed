import os
import subprocess
import sys

import pytest

TEMPLATES = os.path.join(os.path.dirname(__file__), "..")
PLANS = ["diag_plan.py", "scaffold_plan.py"]


@pytest.mark.parametrize("plan", PLANS)
def test_template_plays(plan):
  path = os.path.join(TEMPLATES, plan)
  result = subprocess.run(
    [sys.executable, path],
    capture_output=True, text=True, timeout=120,
  )
  assert result.returncode == 0, (
    f"{plan} failed:\n{result.stderr}\n{result.stdout}"
  )
  assert "done" in result.stdout
