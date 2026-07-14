import sys

import pytest

import ifed_server.phases as phases_module
from ifed_server.phases import load_plan_module


@pytest.fixture(autouse=True)
def clean_plan_cache(tmp_path):
  # Snapshot sys.modules keys before each test so we can undo insertions.
  before = set(sys.modules.keys())
  yield
  phases_module._plan_cache.clear()
  for name in list(sys.modules.keys()):
    if name not in before:
      sys.modules.pop(name, None)


def test_merged_module_exposes_symbols_from_multiple_files(tmp_path):
  plan_dir = tmp_path / "plan1"
  plan_dir.mkdir()
  (plan_dir / "state_types.py").write_text(
    "from typing import NamedTuple\nimport torch\n"
    "class ServerState(NamedTuple):\n  w: torch.Tensor\n"
  )
  (plan_dir / "callbacks.py").write_text(
    "def init(model): pass\n"
    "def prepare(state): pass\n"
    "def aggregate(states): pass\n"
    "def finalize(aggr, inter): pass\n"
  )
  mod = load_plan_module(str(plan_dir))
  assert callable(mod.init)
  assert callable(mod.prepare)
  assert callable(mod.aggregate)
  assert callable(mod.finalize)
  assert hasattr(mod, "ServerState")


def test_empty_plan_py_does_not_prevent_loading_from_sibling_file(tmp_path):
  plan_dir = tmp_path / "plan2"
  plan_dir.mkdir()
  (plan_dir / "plan.py").write_text("")
  (plan_dir / "logic.py").write_text("def prepare(state): return state\n")
  mod = load_plan_module(str(plan_dir))
  assert callable(mod.prepare)


def test_callbacks_load_from_arbitrarily_named_file(tmp_path):
  plan_dir = tmp_path / "plan3"
  plan_dir.mkdir()
  (plan_dir / "logic.py").write_text(
    "def init(model): pass\n"
    "def prepare(s): pass\n"
    "def aggregate(ss): pass\n"
    "def finalize(a, b): pass\n"
  )
  mod = load_plan_module(str(plan_dir))
  assert callable(mod.init)
  assert callable(mod.prepare)
  assert callable(mod.aggregate)
  assert callable(mod.finalize)


def test_server_py_loads_as_ordinary_module(tmp_path):
  plan_dir = tmp_path / "plan4"
  plan_dir.mkdir()
  (plan_dir / "server.py").write_text("def prepare(state): return state\n")
  mod = load_plan_module(str(plan_dir))
  assert callable(mod.prepare)


def test_duplicate_definition_raises_value_error_naming_both_files(tmp_path):
  plan_dir = tmp_path / "plan5"
  plan_dir.mkdir()
  (plan_dir / "a.py").write_text("def prepare(state): return state\n")
  (plan_dir / "b.py").write_text("def prepare(state): return state\n")
  with pytest.raises(ValueError) as exc_info:
    load_plan_module(str(plan_dir))
  msg = str(exc_info.value)
  assert "a.py" in msg
  assert "b.py" in msg


def test_reexport_of_same_object_does_not_raise(tmp_path):
  plan_dir = tmp_path / "plan6"
  plan_dir.mkdir()
  (plan_dir / "model.py").write_text(
    "from typing import NamedTuple\nimport torch\n"
    "class AgentState(NamedTuple):\n  v: torch.Tensor\n"
  )
  (plan_dir / "callbacks.py").write_text(
    "from model import AgentState\n"
    "def prepare(state): pass\n"
  )
  mod = load_plan_module(str(plan_dir))
  assert hasattr(mod, "AgentState")
  assert callable(mod.prepare)


def test_shared_import_of_same_third_party_module_does_not_raise(tmp_path):
  plan_dir = tmp_path / "plan7"
  plan_dir.mkdir()
  (plan_dir / "a.py").write_text("import torch\nA = torch\n")
  (plan_dir / "b.py").write_text("import torch\nB = torch\n")
  load_plan_module(str(plan_dir))


def test_underscore_prefixed_file_is_excluded_from_merge(tmp_path):
  plan_dir = tmp_path / "plan8"
  plan_dir.mkdir()
  (plan_dir / "logic.py").write_text("def prepare(state): return state\n")
  (plan_dir / "_helper.py").write_text("def helper_only(): pass\n")
  mod = load_plan_module(str(plan_dir))
  assert hasattr(mod, "prepare")
  assert not hasattr(mod, "helper_only")


def test_plan_directory_with_no_loadable_modules_raises_value_error(tmp_path):
  plan_dir = tmp_path / "empty_plan"
  plan_dir.mkdir()
  (plan_dir / "_private.py").write_text("X = 1\n")
  with pytest.raises(ValueError, match="No plan modules found"):
    load_plan_module(str(plan_dir))


def test_file_path_input_derives_directory_for_merge(tmp_path):
  plan_dir = tmp_path / "plan9"
  plan_dir.mkdir()
  (plan_dir / "callbacks.py").write_text("def aggregate(states): pass\n")
  (plan_dir / "types.py").write_text(
    "from typing import NamedTuple\nclass S(NamedTuple):\n  x: int\n"
  )
  mod = load_plan_module(str(plan_dir / "callbacks.py"))
  assert callable(mod.aggregate)
  assert hasattr(mod, "S")


def test_total_tensor_elements_counts_numel_recursively():
  import torch
  from typing import NamedTuple

  class S(NamedTuple):
    a: torch.Tensor
    b: torch.Tensor

  state = S(a=torch.zeros(2, 3), b=torch.zeros(4))
  # nested through dict + list to prove recursion
  nested = {"x": [state.a, S(a=state.b, b=torch.zeros(5))]}
  assert phases_module._total_tensor_elements(state) == 6 + 4
  assert phases_module._total_tensor_elements(nested) == 6 + 4 + 5


def test_enforce_element_budgets_rejects_oversized_tensor(monkeypatch):
  import torch
  from typing import NamedTuple

  class S(NamedTuple):
    w: torch.Tensor

  state = S(w=torch.zeros(100))
  monkeypatch.setattr(phases_module, "MAX_STATE_TENSOR_ELEMENTS", 10)
  with pytest.raises(ValueError, match="tensor-element budget"):
    phases_module._enforce_element_budgets(state, "/tmp/state")


def test_enforce_element_budgets_passes_within_caps():
  import torch
  from typing import NamedTuple

  class S(NamedTuple):
    w: torch.Tensor
    xs: list

  # well under both the tensor-element and list-element caps
  phases_module._enforce_element_budgets(S(w=torch.zeros(1000), xs=[1.0, 2.0, 3.0]), "/tmp/state")


def test_load_state_rejects_newer_state_envelope_version(tmp_path):
  import struct
  from ifed._contract import IFED_MAGIC, STATE_ENVELOPE_FORMAT_MAJOR

  # reject before the pickle load, so no native bridge is needed
  blob = IFED_MAGIC + struct.pack("<I", STATE_ENVELOPE_FORMAT_MAJOR + 1) + b"payload"
  state_path = tmp_path / "future_state.pt"
  state_path.write_bytes(blob)
  with pytest.raises(ValueError, match="newer than this server understands"):
    phases_module._load_state(str(state_path))


def test_load_state_accepts_current_state_envelope_version(tmp_path):
  import struct
  import torch
  from ifed._contract import IFED_MAGIC, STATE_ENVELOPE_FORMAT_MAJOR

  # current version + a real pickled payload loads through the IFED single-blob path
  payload = torch._C._pickle_save(torch.zeros(3))
  blob = IFED_MAGIC + struct.pack("<I", STATE_ENVELOPE_FORMAT_MAJOR) + payload
  state_path = tmp_path / "current_state.pt"
  state_path.write_bytes(blob)
  loaded = phases_module._load_state(str(state_path))
  assert torch.equal(loaded, torch.zeros(3))
