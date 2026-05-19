"""Regenerate canon reference files after a compiler change."""

import os
import shutil
import tempfile

from ifed_compiler import compile_plan

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")
PLAN = os.path.join(FIXTURES, "canon_plan.py")

if __name__ == "__main__":
  with tempfile.TemporaryDirectory() as tmp:
    model_class = os.path.join(tmp, "model_class.txt")
    config_json = os.path.join(tmp, "config.json")
    compile_plan(PLAN, os.path.join(tmp, "model.pt"), model_class,
                 extract_config=config_json)

    shutil.copy(model_class, os.path.join(FIXTURES, "canon_model_class.txt"))
    shutil.copy(config_json, os.path.join(FIXTURES, "canon_config.json"))

  print(f"Updated {FIXTURES}/canon_model_class.txt")
  print(f"Updated {FIXTURES}/canon_config.json")
