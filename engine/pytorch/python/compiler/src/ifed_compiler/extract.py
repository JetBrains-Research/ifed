"""Phase 1: Extract server-side plan into a standalone package."""

import inspect
import os
import pathlib
import shutil

import libcst

from ifed_compiler.plan import _load_plan, _find_local_packages, detect


def extract_server(*sources: str, output_dir: str) -> None:
  loaded, plan_dir = _load_plan(*sources)
  model_class = detect(loaded)
  model_file = os.path.realpath(inspect.getsourcefile(model_class) or "")

  os.makedirs(output_dir, exist_ok=True)
  for py_file in sorted(pathlib.Path(plan_dir).glob("*.py")):
    if py_file.name.startswith("_"):
      continue
    src_file = os.path.realpath(str(py_file))
    out_path = os.path.join(output_dir, py_file.name)
    if src_file == model_file:
      with open(src_file, "r") as f:
        tree = libcst.parse_module(f.read())
      tree = tree.visit(_StripServerPlan(model_class.__name__))
      with open(out_path, "w") as f:
        f.write(tree.code)
    else:
      shutil.copy2(src_file, out_path)

  for _, src_dir in _find_local_packages(plan_dir):
    for entry in pathlib.Path(src_dir).iterdir():
      if entry.is_dir() and not entry.name.startswith(("_", ".")):
        dst = os.path.join(output_dir, entry.name)
        if not os.path.exists(dst):
          shutil.copytree(str(entry), dst)


class _StripServerPlan(libcst.CSTTransformer):
  def __init__(self, class_name: str):
    super().__init__()
    self._class_name = class_name

  def leave_ClassDef(self, original_node, updated_node):
    if original_node.name.value != self._class_name:
      return updated_node
    stub = libcst.IndentedBlock(body=[libcst.SimpleStatementLine(body=[libcst.Pass()])])
    return updated_node.with_changes(body=stub)

  def leave_FunctionDef(self, original_node, updated_node):
    if original_node.name.value == "init":
      return libcst.RemovalSentinel.REMOVE
    return updated_node
