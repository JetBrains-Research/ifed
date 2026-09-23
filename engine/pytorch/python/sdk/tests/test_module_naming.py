"""Plan modules are imported under content-derived names.

TorchScript keys registered types on the owning module, so two plans both called
`plan.py` used to claim `__torch__.plan.AgentState` and the second compile failed
with "Can't redefine NamedTuple". Names must also stay stable across runs, since
they are baked into model.pt.
"""

import pathlib
import subprocess
import sys
import textwrap

from ifed.builder.hooks import (
  _collect_dump_template, _collect_load_template, _collect_source_template, _source_template,
)
from ifed.compiler.plan import _module_name, _sibling_imports

PLAN = '''
from typing import Dict, NamedTuple, Optional
import torch
import torch.nn as nn
from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, dump_params, load_params


class Xs(Dataset):
  x = Float()


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
{extra_field}

class ServerState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class M(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=2)
    self.fc = nn.Linear(1, 2)

  def load(self, state: AgentState) -> None:
    load_params(state.params)

  def dump(self) -> AgentState:
    return AgentState({extra_arg})

  def source(self, d: Xs) -> Dict[str, torch.Tensor]:
    return d.tensors()

  def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc(d['x'].unsqueeze(1))

  def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor:
    return o.sum()


def init() -> ServerState:
  return ServerState(params=None)
'''

SHAPE_ONE = {"extra_field": "", "extra_arg": "params=dump_params()"}
SHAPE_TWO = {
  "extra_field": "  metrics: Dict[str, float]\n",
  "extra_arg": 'params=dump_params(), metrics={"_": 0.0}',
}


def _write(tmp_path, name, shape):
  d = tmp_path / name
  d.mkdir()
  (d / "plan.py").write_text(PLAN.format(**shape))
  return d


def test_module_name_is_stable_for_the_same_content(tmp_path):
  a = _write(tmp_path, "a", SHAPE_ONE) / "plan.py"
  b = _write(tmp_path, "b", SHAPE_ONE) / "plan.py"
  assert _module_name(a) == _module_name(b)
  assert _module_name(a).startswith("_ifed_plan_plan_")


def test_module_name_differs_for_different_content(tmp_path):
  a = _write(tmp_path, "a", SHAPE_ONE) / "plan.py"
  b = _write(tmp_path, "b", SHAPE_TWO) / "plan.py"
  assert _module_name(a) != _module_name(b)


def test_module_name_sanitises_non_identifier_stems(tmp_path):
  odd = tmp_path / "my-plan.py"
  odd.write_text("x = 1\n")
  name = _module_name(odd)
  assert "-" not in name and name.isidentifier()


def test_sibling_imports_are_detected(tmp_path):
  (tmp_path / "data.py").write_text("A = 1\n")
  consumer = tmp_path / "agent.py"
  consumer.write_text("from data import A\nimport os\n")
  assert _sibling_imports(consumer, {"agent", "data"}) == {"data"}


def test_two_plans_with_clashing_type_names_compile_in_one_process(tmp_path):
  """The regression this naming exists for."""
  first = _write(tmp_path, "first", SHAPE_ONE)
  second = _write(tmp_path, "second", SHAPE_TWO)
  script = textwrap.dedent(f"""
    from ifed.compiler import compile_plan
    compile_plan({str(first)!r}, output_dir={str(tmp_path / "out1")!r})
    compile_plan({str(second)!r}, output_dir={str(tmp_path / "out2")!r})
    print("BOTH OK")
  """)
  r = subprocess.run([sys.executable, "-c", script], capture_output=True, text=True)
  assert "BOTH OK" in r.stdout, f"rc={r.returncode}\n{r.stdout[-1500:]}\n{r.stderr[-1500:]}"


def test_dependency_order_beats_alphabetical_order(tmp_path):
  """`agent.py` sorts before `data.py` but must be executed after it."""
  d = tmp_path / "plan"
  d.mkdir()
  (d / "data.py").write_text("from typing import NamedTuple\n\nclass Shared(NamedTuple):\n  n: int\n")
  (d / "agent.py").write_text("from data import Shared\n\nVALUE = Shared(n=7)\n")

  script = textwrap.dedent(f"""
    import sys
    from ifed.compiler.plan import _load_plan
    loaded, plan_dir = _load_plan({str(d)!r})
    mods = {{m.__name__.rsplit("_", 1)[0]: m for m in loaded}}
    agent = [m for m in loaded if m.__name__.startswith("_ifed_plan_agent_")][0]
    data = [m for m in loaded if m.__name__.startswith("_ifed_plan_data_")][0]
    # the type agent.py imported must be the very object data.py defines
    assert agent.VALUE.__class__ is data.Shared, "sibling import produced a duplicate type"
    print("SAME OBJECT")
  """)
  r = subprocess.run([sys.executable, "-c", script], capture_output=True, text=True)
  assert "SAME OBJECT" in r.stdout, f"rc={r.returncode}\n{r.stdout[-1200:]}\n{r.stderr[-1200:]}"


# --- the generated model hooks are named by the digest of their own text ---

def test_two_collect_sources_of_the_same_shape_share_one_module():
  # one module per shape, so the template is shared and _install clones it per plan
  assert _collect_source_template(1, "fn") is _collect_source_template(1, "fn")


def test_a_collect_source_over_two_datasets_gets_a_module_of_its_own():
  one = _collect_source_template(1, "fn").__module__
  two = _collect_source_template(2, "fn").__module__
  assert one != two


def test_a_mapper_backed_collect_source_does_not_share_a_free_maps_module():
  mapper = _collect_source_template(1, "obj").__module__
  free = _collect_source_template(1, "fn").__module__
  assert mapper != free


def test_a_collect_source_does_not_share_a_training_sources_module():
  collect = _collect_source_template(1, "fn").__module__
  train = _source_template(1, "fn", ["x"], "target", "Net").__module__
  assert collect != train


def test_the_collect_dump_module_is_stable_across_calls():
  assert _collect_dump_template().__module__ == _collect_dump_template().__module__


def test_the_collect_dump_and_load_do_not_share_a_module():
  assert _collect_dump_template().__module__ != _collect_load_template().__module__


def test_a_generated_hook_module_is_named_after_the_hook():
  name = _collect_dump_template().__module__
  assert name.startswith("_ifed_dump_")
  assert name.isidentifier()


def test_a_generated_hook_is_reachable_in_sys_modules_under_its_own_name():
  fn = _collect_load_template()
  assert sys.modules[fn.__module__].load is fn
