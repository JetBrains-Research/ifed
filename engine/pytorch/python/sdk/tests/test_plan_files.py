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
def test_circular_plan_imports_fail_before_executing_files(tmp_path, stems):
  from ifed.compiler.plan import _load_plan

  for stem, dependency in zip(stems, stems[1:] + stems[:1]):
    (tmp_path / f"{stem}.py").write_text(
      f"raise AssertionError('plan files must not execute')\nimport {dependency}\n"
    )

  with pytest.raises(ValueError) as exc:
    _load_plan(str(tmp_path))

  assert str(exc.value) == f"Circular dependency detected: {' -> '.join((*stems, stems[0]))}"
