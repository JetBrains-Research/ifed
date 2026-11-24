import importlib.util
import os
import pickle
import sys

import pytest

import ifed._adapters as phases_module
from ifed._callbacks import resolve
from ifed._serverplan import CALLBACKS_NAME, dump
from ifed_server_abi import ServerAbi, abi_tag, python_tag, torch_tag
from ifed._wire import CODEC_NAME


def _module(monkeypatch, tmp_path, name, source):
  # Undo only the plan's own aliases and paths. Dependencies may retain module
  # references internally, so evicting every new sys.modules entry is unsafe.
  path = tmp_path / f"{name}.py"
  path.write_text(source)
  if str(tmp_path) not in sys.path:
    monkeypatch.syspath_prepend(str(tmp_path))
  spec = importlib.util.spec_from_file_location(name, str(path))
  module = importlib.util.module_from_spec(spec)
  monkeypatch.setitem(sys.modules, name, module)
  spec.loader.exec_module(module)
  return module


@pytest.mark.parametrize("fails", [False, True])
@pytest.mark.parametrize("existing", [False, True])
def test_module_cleanup_preserves_dependencies(tmp_path, monkeypatch, existing, fails):
  from types import ModuleType

  name = "plan_cleanup"
  dependency = "phase_cleanup_dependency"
  if existing:
    monkeypatch.setitem(sys.modules, name, ModuleType(name))
  previous = sys.modules.get(name)
  previous_path = list(sys.path)
  (tmp_path / f"{dependency}.py").write_text("TOKEN = object()\n")
  source = f"import {dependency}\n"
  if fails:
    source += "raise RuntimeError('plan failed')\n"
  try:
    with pytest.MonkeyPatch.context() as plan_patch:
      if fails:
        with pytest.raises(RuntimeError, match="plan failed"):
          _module(plan_patch, tmp_path, name, source)
      else:
        _module(plan_patch, tmp_path, name, source)
      imported = sys.modules[dependency]

    assert sys.modules.get(name) is previous
    assert sys.path == previous_path
    assert sys.modules[dependency] is imported
    assert __import__(dependency) is imported
  finally:
    sys.modules.pop(dependency, None)


_TYPES_SRC = """
from typing import NamedTuple

class ServerState(NamedTuple):
  step: int

class AgentState(NamedTuple):
  step: int
"""

_CALLBACKS_SRC = """
from plan_types import AgentState, ServerState

def prepare(state: ServerState):
  return AgentState(step=state.step), state.step

def aggregate(states: list[AgentState]) -> AgentState:
  return AgentState(step=sum(s.step for s in states))

def finalize(aggr: AgentState, inter: int) -> ServerState:
  return ServerState(step=aggr.step + inter)
"""

_SIMPLE_SRC = """
def prepare(state: int):
  return state, state

def aggregate(states: list[int]) -> int:
  return sum(states)

def finalize(aggr: int, inter: int) -> int:
  return aggr + inter
"""

_SHARED_SRC = """
from typing import NamedTuple

class ServerState(NamedTuple):
  step: int

def fold(steps):
  return sum(steps)
"""

_SPLIT_CALLBACKS_SRC = """
from plan_shared import ServerState, fold

def prepare(state: ServerState):
  return state.step, state.step

def aggregate(states: list[int]) -> int:
  return fold(states)

def finalize(aggr: int, inter: int) -> ServerState:
  return ServerState(step=aggr + inter)
"""

_THREE = ["aggregate", "finalize", "prepare"]


def _bundle(path, phases) -> str:
  path.write_bytes(
    pickle.dumps({
      "abi": abi_tag(),
      "python": python_tag(),
      "torch": torch_tag(),
      "phases": phases,
    })
  )
  return str(path)


# --- callbacks resolution ---

def test_callbacks_resolved_across_modules_survive_dump_and_load(tmp_path, monkeypatch):
  types_mod = _module(monkeypatch, tmp_path, "plan_types", _TYPES_SRC)
  callbacks_mod = _module(monkeypatch, tmp_path, "plan_callbacks", _CALLBACKS_SRC)

  callbacks = resolve([types_mod, callbacks_mod])
  assert sorted(callbacks) == _THREE
  assert phases_module._get_param_type(callbacks["prepare"], 0) is types_mod.ServerState

  path = tmp_path / "build" / CALLBACKS_NAME
  dump(callbacks, str(path))

  # the reader has no source for the plan, so the bundle must carry it by value
  del sys.modules["plan_callbacks"]
  del sys.modules["plan_types"]
  sys.path.remove(str(tmp_path))

  loaded = ServerAbi(str(path)).phases
  prepare = loaded["prepare"].callback
  aggregate = loaded["aggregate"].callback
  agent_state, inter_state = prepare(types_mod.ServerState(step=2))
  aggr_state = aggregate([agent_state, agent_state])
  assert loaded["finalize"].callback(aggr_state, inter_state).step == 6
  assert phases_module._get_param_type(prepare, 0)._fields == ("step",)
  assert phases_module._resolve_agent_state_cls(aggregate)._fields == ("step",)


def test_split_tree_plan_survives_dump_and_load(tmp_path, monkeypatch):
  shared_dir = tmp_path / "shared" / "src"
  shared_dir.mkdir(parents=True)
  task_dir = tmp_path / "task"
  task_dir.mkdir()
  shared_mod = _module(monkeypatch, shared_dir, "plan_shared", _SHARED_SRC)
  callbacks_mod = _module(monkeypatch, task_dir, "plan_callbacks", _SPLIT_CALLBACKS_SRC)

  callbacks = resolve([callbacks_mod])
  assert sorted(callbacks) == _THREE

  path = tmp_path / "build" / CALLBACKS_NAME
  dump(callbacks, str(path))

  # the helper lives outside the plan directory, so only a by-value bundle carries it
  del sys.modules["plan_callbacks"]
  del sys.modules["plan_shared"]
  sys.path.remove(str(task_dir))
  sys.path.remove(str(shared_dir))

  loaded = ServerAbi(str(path)).phases
  agent_state, inter_state = loaded["prepare"].callback(shared_mod.ServerState(step=2))
  aggr_state = loaded["aggregate"].callback([agent_state, agent_state])
  assert loaded["finalize"].callback(aggr_state, inter_state).step == 6


def test_no_module_name_is_privileged(tmp_path, monkeypatch):
  logic = _module(monkeypatch, tmp_path, "plan_logic", _SIMPLE_SRC)
  server = _module(monkeypatch, tmp_path, "server", _SIMPLE_SRC)
  assert sorted(resolve([logic])) == _THREE
  assert sorted(resolve([server])) == _THREE


def test_module_defining_nothing_is_ignored(tmp_path, monkeypatch):
  empty = _module(monkeypatch, tmp_path, "plan_empty", "")
  logic = _module(monkeypatch, tmp_path, "plan_logic", _SIMPLE_SRC)
  assert sorted(resolve([empty, logic])) == _THREE


def test_conflicting_definition_names_both_modules(tmp_path, monkeypatch):
  first = _module(monkeypatch, tmp_path, "plan_a", "def prepare(state: int): return state, state\n")
  second = _module(monkeypatch, tmp_path, "plan_b", "def prepare(state: int): return state, state\n")
  with pytest.raises(ValueError) as exc_info:
    resolve([first, second])
  msg = str(exc_info.value)
  assert "plan_a.py" in msg
  assert "plan_b.py" in msg


def test_reexported_callback_is_not_a_conflict(tmp_path, monkeypatch):
  owner = _module(monkeypatch, tmp_path, "plan_owner", _SIMPLE_SRC)
  reexport = _module(
    monkeypatch, tmp_path, "plan_reexport", "from plan_owner import aggregate, finalize, prepare\n"
  )
  callbacks = resolve([owner, reexport])
  assert sorted(callbacks) == _THREE
  assert callbacks["prepare"] is owner.prepare


def test_plan_without_callbacks_resolves_to_nothing(tmp_path, monkeypatch):
  first = _module(monkeypatch, tmp_path, "plan_only_a", "import torch\nA = torch\n")
  second = _module(monkeypatch, tmp_path, "plan_only_b", "import torch\nB = torch\n")
  assert resolve([first, second]) == {}


def test_partial_callback_set_names_what_is_missing(tmp_path, monkeypatch):
  partial = _module(
    monkeypatch, tmp_path, "plan_partial",
    "def prepare(state: int): return state, state\n"
    "def aggregate(states: list[int]) -> int: return sum(states)\n",
  )
  with pytest.raises(ValueError, match="Incomplete server plan") as exc_info:
    resolve([partial])
  assert "finalize" in str(exc_info.value)


def test_explicitly_passed_callback_wins_over_discovery(tmp_path, monkeypatch):
  logic = _module(monkeypatch, tmp_path, "plan_logic", _SIMPLE_SRC)

  def prepare(state: int):
    return state, state

  callbacks = resolve([logic], prepare=prepare)
  assert callbacks["prepare"] is prepare
  assert callbacks["aggregate"] is logic.aggregate


# --- the bundle on disk ---

def test_dump_refuses_an_incomplete_bundle(tmp_path):
  path = tmp_path / CALLBACKS_NAME
  with pytest.raises(ValueError, match="expected exactly"):
    dump({"prepare": len}, str(path))
  assert not path.exists()


def test_load_reports_a_missing_bundle(tmp_path):
  with pytest.raises(ValueError, match="No server plan at"):
    ServerAbi(str(tmp_path / CALLBACKS_NAME))


def test_load_rejects_a_malformed_bundle(tmp_path):
  path = tmp_path / CALLBACKS_NAME
  path.write_bytes(b"not a pickle")
  with pytest.raises((pickle.UnpicklingError, EOFError, ValueError)):
    ServerAbi(str(path))


def test_load_rejects_a_bundle_that_is_not_a_dict(tmp_path):
  path = _bundle(tmp_path / CALLBACKS_NAME, ["prepare", "aggregate", "finalize"])
  with pytest.raises(ValueError, match="expected a dict of server callbacks"):
    ServerAbi(path)


def test_load_rejects_a_bundle_missing_a_callback(tmp_path):
  path = _bundle(tmp_path / CALLBACKS_NAME, {"prepare": len, "aggregate": len})
  with pytest.raises(ValueError, match="expected exactly"):
    ServerAbi(path)


def test_load_rejects_a_non_callable_callback(tmp_path):
  path = _bundle(
    tmp_path / CALLBACKS_NAME, {"prepare": len, "aggregate": len, "finalize": 3}
  )
  with pytest.raises(ValueError, match="not a callable"):
    ServerAbi(path)


def test_load_rejects_a_bundle_from_a_different_abi_major(tmp_path):
  path = tmp_path / CALLBACKS_NAME
  major = int(abi_tag().split(".")[0])
  path.write_bytes(pickle.dumps({"abi": f"{major + 1}.0.0", "phases": {}}))
  with pytest.raises(ValueError, match="declares ABI"):
    ServerAbi(str(path))


def test_load_rejects_a_bundle_with_no_abi_marker(tmp_path):
  path = tmp_path / CALLBACKS_NAME
  path.write_bytes(pickle.dumps({"phases": {}}))
  with pytest.raises(ValueError, match="declares ABI"):
    ServerAbi(str(path))


def test_load_accepts_another_patch_of_the_same_abi_major(tmp_path, monkeypatch):
  # compatibility is keyed on major, so a patch release must not invalidate a built plan
  import cloudpickle

  mod = _module(monkeypatch, tmp_path, "plan_logic", _SIMPLE_SRC)
  built = tmp_path / "build" / CALLBACKS_NAME
  dump(resolve([mod]), str(built))
  raw = cloudpickle.loads(built.read_bytes())
  raw["abi"] = f"{abi_tag().split('.')[0]}.99.99"
  path = tmp_path / CALLBACKS_NAME
  path.write_bytes(cloudpickle.dumps(raw))

  assert sorted(ServerAbi(str(path)).phases) == _THREE


def test_dumped_bundle_declares_the_abi_version_and_three_adapters(tmp_path, monkeypatch):
  path = tmp_path / "build" / CALLBACKS_NAME
  mod = _module(monkeypatch, tmp_path, "plan_logic", _SIMPLE_SRC)
  dump(resolve([mod]), str(path))

  import cloudpickle
  raw = cloudpickle.loads(path.read_bytes())
  assert raw["abi"] == abi_tag()
  assert raw["python"] == python_tag()
  assert raw["torch"] == torch_tag()
  assert sorted(raw["phases"]) == _THREE

  phases = ServerAbi(str(path)).phases
  assert sorted(phases) == _THREE
  for adapter in phases.values():
    assert callable(adapter)


# --- state file header ---

def test_payload_of_rejects_a_mismatched_magic(tmp_path):
  from ifed._wire import CPKL_MAGIC, IFED_MAGIC, payload_of, write_blob

  path = tmp_path / "state.bin"
  write_blob(str(path), CPKL_MAGIC, b"body")
  assert payload_of(str(path), CPKL_MAGIC) == b"body"
  with pytest.raises(ValueError, match="does not start with IFED magic"):
    payload_of(str(path), IFED_MAGIC)


def test_payload_of_ignores_the_version_field(tmp_path):
  """The bridge writes a 4-byte LE version after the magic, not padding."""
  from ifed._wire import IFED_MAGIC, payload_of

  path = tmp_path / "agent.bin"
  path.write_bytes(IFED_MAGIC + (1).to_bytes(4, "little") + b"payload")
  assert payload_of(str(path), IFED_MAGIC) == b"payload"


def test_payload_of_rejects_a_truncated_header(tmp_path):
  from ifed._wire import IFED_MAGIC, payload_of

  path = tmp_path / "short.bin"
  path.write_bytes(IFED_MAGIC)
  with pytest.raises(ValueError, match="shorter than the 8-byte header"):
    payload_of(str(path), IFED_MAGIC)


def test_load_rejects_a_bundle_built_on_another_python_minor(tmp_path):
  path = tmp_path / CALLBACKS_NAME
  path.write_bytes(pickle.dumps(
    {"abi": abi_tag(), "python": "3.4", "torch": torch_tag(), "phases": {}}
  ))
  with pytest.raises(ValueError, match="compiled for Python 3.4"):
    ServerAbi(str(path))


def test_load_rejects_a_bundle_built_against_another_torch_minor(tmp_path):
  path = tmp_path / CALLBACKS_NAME
  path.write_bytes(pickle.dumps(
    {"abi": abi_tag(), "python": python_tag(), "torch": "1.9", "phases": {}}
  ))
  with pytest.raises(ValueError, match="compiled against torch 1.9"):
    ServerAbi(str(path))
