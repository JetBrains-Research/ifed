"""A dumped bundle must load where the SDK is not installed — that is the whole split."""

import subprocess
import sys
import textwrap
from pathlib import Path

import pytest

import ifed_server_abi
from ifed._callbacks import resolve
from ifed._adapters import BY_PHASE
from ifed._serverplan import dump, verify

# uses ifed.metrics types, so the bundle must carry SDK-owned classes by value
_PLAN = '''
from typing import Dict, NamedTuple, Optional
import torch
from ifed import MetricsBundle, aggregate_metrics


class ServerState(NamedTuple):
  step: int


class AgentState(NamedTuple):
  step: int
  metrics: MetricsBundle


class InterState(NamedTuple):
  step: int


class AggrState(NamedTuple):
  step: int


def prepare(server_state: ServerState):
  return (
    AgentState(step=server_state.step, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(step=server_state.step),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  pooled, _ = aggregate_metrics([s.metrics for s in agent_states])
  return AggrState(step=sum(s.step for s in agent_states))


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(step=aggr_state.step + inter_state.step)
'''

# Referencing the package makes cloudpickle traverse its module attributes, including
# ifed.remote after remote submission has loaded it.
_MODULE_PLAN = ("import ifed\n" + _PLAN).replace(
  "metrics=MetricsBundle(", "metrics=ifed.MetricsBundle("
).replace("pooled, _ = aggregate_metrics(", "pooled, _ = ifed.aggregate_metrics(")


# Blocks the SDK the way an executor venv does: ifed_server_abi and torch present, ifed absent.
_READER = '''
import sys

class Blocker:
  def find_module(self, name, path=None): return self.find_spec(name, path)
  def find_spec(self, name, path=None, target=None):
    if name.split(".")[0] == "ifed":
      raise ImportError("no ifed on this reader: " + name)
    return None

sys.meta_path.insert(0, Blocker())

import cloudpickle, ifed_server_abi
with open(sys.argv[1], "rb") as f:
  bundle = cloudpickle.loads(f.read())
assert bundle["abi"] == ifed_server_abi.abi_tag(), bundle["abi"]
assert sorted(bundle["phases"]) == sorted(ifed_server_abi.NAMES), sorted(bundle["phases"])
for name, adapter in bundle["phases"].items():
  assert callable(adapter), name
  assert callable(adapter.callback), name
# Exercise the callbacks here too: unpickling a by-value SDK module in the writer
# process can restore its classes onto live SDK classes through cloudpickle's tracker.
prepare = bundle["phases"]["prepare"].callback
server_state = prepare.__annotations__["server_state"](step=2)
agent_state, inter_state = prepare(server_state)
aggr_state = bundle["phases"]["aggregate"].callback([agent_state, agent_state])
result = bundle["phases"]["finalize"].callback(aggr_state, inter_state)
assert result.step == 6, result
leaked = [m for m in sys.modules if m.split(".")[0] == "ifed"]
assert not leaked, leaked
print("OK")
'''


def _dumped(tmp_path, monkeypatch, source=_PLAN):
  src = tmp_path / "plan_selfcontained.py"
  src.write_text(textwrap.dedent(source))
  monkeypatch.syspath_prepend(str(tmp_path))
  import importlib

  module = importlib.import_module("plan_selfcontained")
  bundle = tmp_path / "callbacks.pkl"
  try:
    dump(resolve([module]), str(bundle))
  finally:
    del sys.modules["plan_selfcontained"]
  return bundle


def _assert_loads_without_sdk(tmp_path, bundle):
  reader = tmp_path / "reader.py"
  reader.write_text(textwrap.dedent(_READER))

  done = subprocess.run(
    [sys.executable, str(reader), str(bundle)], capture_output=True, text=True
  )
  assert done.returncode == 0, f"stdout:\n{done.stdout}\nstderr:\n{done.stderr}"
  assert "OK" in done.stdout


def test_bundle_loads_with_no_sdk_on_the_reader(tmp_path, monkeypatch):
  _assert_loads_without_sdk(tmp_path, _dumped(tmp_path, monkeypatch))


def test_package_module_reference_reports_direct_import_remedy(tmp_path, monkeypatch):
  import cloudpickle
  import ifed
  import ifed.remote

  registered = cloudpickle.list_registry_pickle_by_value()
  with pytest.raises(ValueError, match="from ifed import X"):
    _dumped(tmp_path, monkeypatch, _MODULE_PLAN)
  assert not (tmp_path / "callbacks.pkl").exists()
  assert cloudpickle.list_registry_pickle_by_value() == registered
  assert ifed.remote is sys.modules["ifed.remote"]

  # Applying the suggested import style works with the real SDK and remote loaded.
  bundle = _dumped(tmp_path, monkeypatch, _PLAN)
  _assert_loads_without_sdk(tmp_path, bundle)
  verify(str(bundle))


@pytest.mark.parametrize("module_name", ["ifed.task", "ifed._progress", "ifed.cli"])
def test_stateful_sdk_module_capture_reports_direct_import_remedy(tmp_path, module_name):
  import cloudpickle
  import importlib

  module = importlib.import_module(module_name)

  def callback(*args):
    return module

  path = tmp_path / "callbacks.pkl"
  registered = cloudpickle.list_registry_pickle_by_value()
  with pytest.raises(ValueError, match="Cannot bundle stateful SDK module.*from ifed\\."):
    ifed_server_abi.save({name: callback for name in ifed_server_abi.NAMES}, path)
  assert not path.exists()
  assert cloudpickle.list_registry_pickle_by_value() == registered


def test_helper_sdk_module_bundle_loads_and_runs_without_sdk(tmp_path, monkeypatch):
  from ifed.metrics import Metrics

  original_globals = Metrics.track_avg.__globals__
  source = ("from ifed import metrics as M\n" + _PLAN).replace(
    "metrics=MetricsBundle(", "metrics=M.MetricsBundle("
  ).replace("pooled, _ = aggregate_metrics(", "pooled, _ = M.aggregate_metrics(")
  bundle = _dumped(tmp_path, monkeypatch, source)
  _assert_loads_without_sdk(tmp_path, bundle)
  assert Metrics.track_avg.__globals__ is original_globals


def test_bundle_bytes_carry_no_oauth_client_secret(tmp_path, monkeypatch):
  from ifed.remote import _auth

  # The current client reads credentials from disk; simulate a sensitive module global.
  secret = "test-client-secret-must-stay-local"
  monkeypatch.setattr(_auth, "CLIENT_SECRET", secret, raising=False)
  bundle = _dumped(tmp_path, monkeypatch)
  assert b"GOCSPX" not in bundle.read_bytes()
  assert secret.encode() not in bundle.read_bytes()


def test_remote_function_capturing_secret_is_rejected(tmp_path, monkeypatch):
  from ifed.remote import _auth

  # Model a remote helper reading a sensitive module global without replacing the SDK.
  namespace = {"__name__": _auth.__name__, "CLIENT_SECRET": "test-client-secret-must-stay-local"}
  exec("def _bundle_secret_probe():\n  return CLIENT_SECRET\n", namespace)
  monkeypatch.setattr(_auth, "_bundle_secret_probe", namespace["_bundle_secret_probe"], raising=False)
  source = "from ifed.remote._auth import _bundle_secret_probe\n" + _PLAN.replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n  _bundle_secret_probe()",
  )
  with pytest.raises(ValueError, match="Cannot bundle client-only module 'ifed.remote._auth'"):
    _dumped(tmp_path, monkeypatch, source)
  assert not (tmp_path / "callbacks.pkl").exists()


def test_remote_modules_are_not_embedding_candidates():
  from ifed.remote import _auth

  embedded = ifed_server_abi._embedded_modules()
  assert _auth not in embedded
  assert not any(m.__name__ == "ifed.remote" or m.__name__.startswith("ifed.remote.")
                 for m in embedded)
  assert sys.modules["ifed"] in embedded


@pytest.mark.parametrize("captured", ["module", "function", "class", "instance"])
def test_bundle_rejects_remote_objects_in_callback_closures(tmp_path, captured):
  import cloudpickle
  from ifed.remote import _auth

  remote = {
    "module": _auth,
    "function": _auth._refresh,
    "class": _auth.AuthError,
    "instance": _auth.AuthError("test"),
  }[captured]

  def callback(*args):
    return remote

  path = tmp_path / "callbacks.pkl"
  registered = cloudpickle.list_registry_pickle_by_value()
  with pytest.raises(ValueError, match="Cannot bundle client-only module 'ifed.remote._auth'"):
    ifed_server_abi.save({name: callback for name in ifed_server_abi.NAMES}, path)
  assert not path.exists()
  assert cloudpickle.list_registry_pickle_by_value() == registered


def test_dump_rejects_a_remote_function_in_callback_globals(tmp_path, monkeypatch):
  source = "from ifed.remote._auth import _refresh\n" + _PLAN.replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n  _refresh({})",
  )
  with pytest.raises(ValueError, match="Cannot bundle client-only module 'ifed.remote._auth'"):
    _dumped(tmp_path, monkeypatch, source)
  assert not (tmp_path / "callbacks.pkl").exists()


def test_dry_run_timeout_stops_the_child_and_removes_scratch_files(tmp_path, monkeypatch):
  from ifed import _dryrun

  marker = tmp_path / "callback-started"
  source = "import time\n" + _PLAN.replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n"
    f"  with open({str(marker)!r}, 'w') as f:\n    f.write('started')\n"
    "  time.sleep(60)",
  )
  bundle = _dumped(tmp_path, monkeypatch, source)
  processes = []
  popen = subprocess.Popen

  def start(*args, **kwargs):
    process = popen(*args, **kwargs)
    processes.append(process)
    return process

  monkeypatch.setattr(subprocess, "Popen", start)
  monkeypatch.setattr(_dryrun, "_TIMEOUT_SECONDS", 5)
  with pytest.raises(TimeoutError, match="Callback verification timed out after 5 seconds") as error:
    verify(str(bundle))

  assert marker.read_text() == "started"
  assert str(bundle) in str(error.value)
  assert "verify=False" in str(error.value)
  process, = processes
  assert process.returncode is not None
  assert process.returncode != 0
  assert not Path(process.args[4]).exists()


def test_dry_run_without_a_blocking_callback_returns(tmp_path, monkeypatch):
  verify(str(_dumped(tmp_path, monkeypatch)))


def test_dump_rejects_a_call_time_sdk_import(tmp_path, monkeypatch):
  src = tmp_path / "plan_late_import.py"
  src.write_text(textwrap.dedent(_PLAN).replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n  import ifed.server",
  ))
  monkeypatch.syspath_prepend(str(tmp_path))
  import importlib

  module = importlib.import_module("plan_late_import")
  try:
    with pytest.raises(ValueError, match="inside the function body"):
      dump(resolve([module]), str(tmp_path / "callbacks.pkl"))
  finally:
    del sys.modules["plan_late_import"]


def test_dry_run_catches_an_import_the_static_pass_cannot_see(tmp_path, monkeypatch):
  """A call-time import one frame down is invisible to bytecode inspection of the callback."""
  src = tmp_path / "plan_helper_import.py"
  src.write_text(textwrap.dedent(_PLAN).replace(
    "def prepare(server_state: ServerState):",
    "def _helper():\n  from ifed.server import push_metrics\n\n\n"
    "def prepare(server_state: ServerState):\n  _helper()",
  ))
  monkeypatch.syspath_prepend(str(tmp_path))
  import importlib

  module = importlib.import_module("plan_helper_import")
  try:
    callbacks = resolve([module])
    # the static pass is clean: prepare()'s own body has no SDK import
    from ifed._serverplan import _reject_call_time_imports

    _reject_call_time_imports(callbacks["prepare"])

    bundle = tmp_path / "callbacks.pkl"
    ifed_server_abi.save(
      {n: BY_PHASE[n](callbacks[n]) for n in ifed_server_abi.NAMES}, str(bundle)
    )
    with pytest.raises(ValueError, match="imports the SDK where it is not installed"):
      verify(str(bundle))
  finally:
    del sys.modules["plan_helper_import"]
