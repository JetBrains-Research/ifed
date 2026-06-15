"""Regenerate canon reference files after a compiler change."""

import os
import shutil
import tempfile

from ifed_compiler import compile_plan

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
PLAN = os.path.join(FIXTURES, "canon_plan.py")

if __name__ == "__main__":
  with tempfile.TemporaryDirectory() as tmp:
    compile_plan(PLAN, output_dir=tmp)
    shutil.copy(
      os.path.join(tmp, "agent", "config.json"),
      os.path.join(FIXTURES, "canon_config.json"),
    )
  print(f"Updated {FIXTURES}/canon_config.json")
