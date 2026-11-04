"""Which files in a task directory are part of the plan."""

import subprocess
import sys
import textwrap

import pytest

PLAN = """
from typing import NamedTuple


class ServerState(NamedTuple):
  round: int


def prepare(state: ServerState):
  return state.round, state.round
"""

# a helper the loader must not execute, and whose public name would otherwise conflict
HELPER = """
raise AssertionError("a _-prefixed helper must not be imported")


def prepare(state):
  return state, state
"""


def _run(script: str):
  return subprocess.run([sys.executable, "-c", textwrap.dedent(script)], capture_output=True, text=True)


def test_underscore_prefixed_file_is_not_part_of_the_plan(tmp_path):
  d = tmp_path / "task"
  d.mkdir()
  (d / "plan.py").write_text(PLAN)
  (d / "_create_data.py").write_text(HELPER)

  r = _run(f"""
    import os
    from ifed.compiler.plan import _load_plan
    modules, plan_dir = _load_plan({str(d)!r})
    names = sorted(os.path.basename(m.__file__) for m in modules)
    assert names == ["plan.py"], names
    print("HELPER SKIPPED")
  """)
  assert "HELPER SKIPPED" in r.stdout, f"rc={r.returncode}\n{r.stdout[-1200:]}\n{r.stderr[-1200:]}"


def test_underscore_prefixed_file_passed_explicitly_is_still_skipped(tmp_path):
  d = tmp_path / "task"
  d.mkdir()
  (d / "plan.py").write_text(PLAN)
  helper = d / "_create_data.py"
  helper.write_text(HELPER)

  r = _run(f"""
    import os
    from ifed.compiler.plan import _load_plan
    modules, plan_dir = _load_plan({str(d / 'plan.py')!r}, {str(helper)!r})
    names = sorted(os.path.basename(m.__file__) for m in modules)
    assert names == ["plan.py"], names
    print("HELPER SKIPPED")
  """)
  assert "HELPER SKIPPED" in r.stdout, f"rc={r.returncode}\n{r.stdout[-1200:]}\n{r.stderr[-1200:]}"


def test_detect_raises_when_multiple_models_declare_federate(tmp_path):
  """Which model is the plan's must be unambiguous; two federate() models is a mistake."""
  model = textwrap.dedent('''
    class {name}(FederatedModel):
      def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=1)
        self.fc = nn.Linear(1, 1)
      def forward(self, x: torch.Tensor) -> torch.Tensor:
        return self.fc(x)
  ''')
  plan = tmp_path / "plan_multi.py"
  plan.write_text(
    "import torch\nimport torch.nn as nn\n"
    "from ifed import FederatedModel, Flow, Optimizer\n"
    + model.format(name="ModelA") + model.format(name="ModelB")
  )

  from ifed.compiler.plan import _load_plan, detect

  loaded, _ = _load_plan(str(plan))
  with pytest.raises(ValueError, match="Multiple FederatedModel subclasses"):
    detect(loaded)


@pytest.mark.parametrize("stems", [("alpha", "beta"), ("alpha", "beta", "gamma")])
@pytest.mark.parametrize("import_style", ["from", "attribute"])
def test_failing_circular_plan_imports_report_cycle(tmp_path, stems, import_style):
  from ifed.compiler.plan import _load_plan

  for stem, dependency in zip(stems, stems[1:] + stems[:1]):
    source = (f"from {dependency} import VALUE\n" if import_style == "from"
              else f"import {dependency}\nVALUE = {dependency}.VALUE\n")
    (tmp_path / f"{stem}.py").write_text(source)

  with pytest.raises(ValueError) as exc:
    _load_plan(str(tmp_path))

  # Dependency-first loading starts at the last module in this cycle.
  cycle = (*stems[-1:], *stems[:-1], stems[-1])
  assert str(exc.value) == f"Circular dependency detected: {' -> '.join(cycle)}"
  assert isinstance(exc.value.__cause__, (ImportError, AttributeError))


@pytest.mark.parametrize("import_style", ["from", "attribute"])
def test_overlapping_cycles_report_the_failing_import_path(tmp_path, monkeypatch, import_style):
  from ifed.compiler import plan

  (tmp_path / "alpha.py").write_text("import beta\nimport gamma\nA = 1\n")
  source = ("from alpha import A\nB = A\n" if import_style == "from"
            else "import alpha\nB = alpha.A\n")
  (tmp_path / "beta.py").write_text(source)
  (tmp_path / "gamma.py").write_text("import alpha\nC = 3\n")

  # Record alpha -> gamma -> alpha first, regardless of Python's hash seed.
  # Loading gamma then executes alpha -> beta, where beta reads alpha too early.
  sibling_imports = plan._sibling_imports
  monkeypatch.setattr(plan, "_sibling_imports",
                      lambda path, stems: sorted(sibling_imports(path, stems), reverse=True))

  with pytest.raises(ValueError) as exc:
    plan._load_plan(str(tmp_path))

  assert str(exc.value) == "Circular dependency detected: alpha -> beta -> alpha"
  assert isinstance(exc.value.__cause__, (ImportError, AttributeError))


def test_plain_import_cycle_loads_and_functions_work(tmp_path):
  from ifed.compiler.plan import _load_plan

  (tmp_path / "alpha.py").write_text("import beta\nA = 1\ndef f(): return beta.B\n")
  (tmp_path / "beta.py").write_text("import alpha\nB = 2\ndef g(): return alpha.A\n")

  (alpha, beta), _ = _load_plan(str(tmp_path))

  assert alpha.f() == 2
  assert beta.g() == 1


@pytest.mark.parametrize("source", [
  "from typing import TYPE_CHECKING\nif TYPE_CHECKING:\n  import alpha\nB = 2\n",
  "def g():\n  import alpha\n  return alpha.A\nB = 2\n",
])
def test_non_executed_circular_import_loads(tmp_path, source):
  from ifed.compiler.plan import _load_plan

  (tmp_path / "alpha.py").write_text("from beta import B\nA = 1\n")
  (tmp_path / "beta.py").write_text(source)

  (alpha, beta), _ = _load_plan(str(tmp_path))

  assert alpha.B == beta.B == 2


@pytest.mark.parametrize("error", ["ImportError", "AttributeError", "RuntimeError"])
def test_unrelated_loading_error_is_preserved_despite_cycle(tmp_path, error):
  from ifed.compiler.plan import _load_plan

  (tmp_path / "alpha.py").write_text("import beta\n")
  (tmp_path / "beta.py").write_text("import alpha\n")
  (tmp_path / "other.py").write_text(f"raise {error}('unrelated failure')\n")

  with pytest.raises({"ImportError": ImportError, "AttributeError": AttributeError,
                      "RuntimeError": RuntimeError}[error], match="unrelated failure"):
    _load_plan(str(tmp_path))


@pytest.mark.parametrize("stem", ["alpha", "beta"])
@pytest.mark.parametrize("source, error, message", [
  ("import ifed_nonexistent_dependency_180", ModuleNotFoundError, "ifed_nonexistent_dependency_180"),
  ("import os\nX = os.no_such_attr", AttributeError, "no_such_attr"),
  ("X = object().no_such_attr", AttributeError, "no_such_attr"),
  ("from os import ifed_nonexistent_attribute_180", ImportError, "ifed_nonexistent_attribute_180"),
])
def test_unrelated_error_in_cycle_member_is_preserved(tmp_path, stem, source, error, message):
  from ifed.compiler.plan import _load_plan

  (tmp_path / "alpha.py").write_text("import beta\n")
  (tmp_path / "beta.py").write_text("import alpha\n")
  with (tmp_path / f"{stem}.py").open("a") as plan_file:
    plan_file.write(source + "\n")

  with pytest.raises(error, match=message) as exc:
    _load_plan(str(tmp_path))

  assert exc.value.__cause__ is None


@pytest.mark.parametrize("source, error", [
  ("X = alpha.MISSING", AttributeError),
  ("from alpha import MISSING", ImportError),
])
def test_missing_name_in_fully_loaded_cycle_member_is_preserved(tmp_path, source, error):
  from ifed.compiler.plan import _load_plan

  (tmp_path / "alpha.py").write_text("import beta\nA = 1\n")
  (tmp_path / "beta.py").write_text("import alpha\n" + source + "\n")

  with pytest.raises(error, match="MISSING"):
    _load_plan(str(tmp_path))
