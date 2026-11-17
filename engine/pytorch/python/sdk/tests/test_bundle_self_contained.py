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
prepare = bundle["phases"]["prepare"].callback
agent, inter = prepare(prepare.__annotations__["server_state"](step=7))
aggr = bundle["phases"]["aggregate"].callback([agent, agent])
result = bundle["phases"]["finalize"].callback(aggr, inter)
assert result.step == 21, result
assert agent.metrics.scalars == {}, agent.metrics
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


def test_bundle_loads_with_no_sdk_on_the_reader(tmp_path, monkeypatch):
  bundle = _dumped(tmp_path, monkeypatch)
  _assert_reader(bundle, tmp_path)


def _assert_reader(bundle, tmp_path):
  reader = tmp_path / "reader.py"
  reader.write_text(textwrap.dedent(_READER))

  done = subprocess.run(
    [sys.executable, str(reader), str(bundle)], capture_output=True, text=True
  )
  assert done.returncode == 0, f"stdout:\n{done.stdout}\nstderr:\n{done.stderr}"
  assert "OK" in done.stdout


def _module_import_plan(namespace="ifed", import_="import ifed"):
  return (_PLAN.replace("from ifed import MetricsBundle, aggregate_metrics", import_)
          .replace("MetricsBundle", f"{namespace}.MetricsBundle")
          .replace("aggregate_metrics(", f"{namespace}.aggregate_metrics("))


@pytest.mark.parametrize("namespace, import_", [
  ("ifed", "import ifed"),
  ("sdk", "import ifed as sdk"),
  ("ifed.metrics", "import ifed.metrics"),
  ("metrics", "from ifed import metrics"),
])
def test_module_attributes_execute_without_sdk(tmp_path, monkeypatch, namespace, import_):
  _assert_reader(_dumped(tmp_path, monkeypatch, _module_import_plan(namespace, import_)), tmp_path)


@pytest.mark.parametrize("expression", [
  'getattr(ifed, "MetricsBundle")',
  'getattr(ifed.metrics, "MetricsBundle")',
  'getattr(ifed, "metrics").MetricsBundle',
])
def test_literal_getattr_executes_without_sdk(tmp_path, monkeypatch, expression):
  source = _module_import_plan().replace("ifed.MetricsBundle(scalars=", expression + "(scalars=")
  _assert_reader(_dumped(tmp_path, monkeypatch, source), tmp_path)


def test_helper_adds_attributes_after_sdk_namespace_was_written(tmp_path, monkeypatch):
  source = _module_import_plan().replace(
    "def aggregate(agent_states: list[AgentState]) -> AggrState:",
    "def pool(states):\n  return ifed.aggregate_metrics(states)\n\n\n"
    "def aggregate(agent_states: list[AgentState]) -> AggrState:",
  ).replace("pooled, _ = ifed.aggregate_metrics(", "pooled, _ = pool(")
  _assert_reader(_dumped(tmp_path, monkeypatch, source), tmp_path)


@pytest.mark.parametrize(
  "plan", [_module_import_plan(), "import ifed\n" + _PLAN], ids=["module-imports", "named-imports"],
)
@pytest.mark.parametrize("sdk_access", [
  pytest.param("sdk.aggregate_metrics([state.metrics for state in agent_states])", id="function"),
  pytest.param(
    "class Probe:\n  name = sdk.Tokenizer.__name__\nassert Probe.name == 'Tokenizer'",
    id="class",
  ),
  pytest.param(
    "class Probe:\n  name = getattr(sdk, 'Tokenizer').__name__\nassert Probe.name == 'Tokenizer'",
    id="class-literal-getattr-closure",
  ),
  pytest.param(
    "class Probe:\n  name = getattr(ifed, 'Tokenizer').__name__\nassert Probe.name == 'Tokenizer'",
    id="class-literal-getattr-global",
  ),
])
def test_sdk_module_in_a_closure_executes_without_sdk(tmp_path, monkeypatch, sdk_access, plan):
  source = plan + f'''

def wrap(callback):
  sdk = ifed
  def aggregate(agent_states):
{textwrap.indent(sdk_access, "    ")}
    return callback(agent_states)
  return aggregate

aggregate = wrap(aggregate)
'''
  _assert_reader(_dumped(tmp_path, monkeypatch, source), tmp_path)


def test_class_local_getattr_is_not_treated_as_builtin(tmp_path, monkeypatch):
  source = _module_import_plan().replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n"
    "  class Probe:\n"
    "    getattr = lambda module, name: module.MetricsBundle\n"
    "    cls = getattr(ifed, 'Tokenizer')",
  )
  with pytest.raises(ValueError, match="uses SDK module 'ifed' dynamically"):
    _dumped(tmp_path, monkeypatch, source)
  assert not (tmp_path / "callbacks.pkl").exists()


def test_sdk_attributes_in_nested_code_execute_without_sdk(tmp_path, monkeypatch):
  source = _module_import_plan().replace(
    "pooled, _ = ifed.aggregate_metrics([s.metrics for s in agent_states])",
    "pool = lambda states: ifed.aggregate_metrics([s.metrics for s in states])\n"
    "  pooled, _ = pool(agent_states)",
  )
  _assert_reader(_dumped(tmp_path, monkeypatch, source), tmp_path)


def test_module_bundle_excludes_unrelated_sdk_state_and_secrets(tmp_path, monkeypatch):
  import threading
  import ifed
  from ifed.remote import _auth

  secret = "test-unused-sdk-and-client-secret"
  monkeypatch.setattr(ifed, "unused_secret", secret, raising=False)
  monkeypatch.setattr(ifed, "unused_lock", threading.Lock(), raising=False)
  monkeypatch.setattr(_auth, "CLIENT_SECRET", secret, raising=False)
  bundle = _dumped(tmp_path, monkeypatch, _module_import_plan())
  assert secret.encode() not in bundle.read_bytes()
  _assert_reader(bundle, tmp_path)


@pytest.mark.parametrize("native_module", ["classes", "ops"])
def test_torch_module_subclasses_are_imported_by_reference(tmp_path, monkeypatch, native_module):
  source = _PLAN.replace(
    "def prepare(server_state: ServerState):",
    f"def prepare(server_state: ServerState):\n  assert torch.{native_module} is not None",
  )
  _assert_reader(_dumped(tmp_path, monkeypatch, source), tmp_path)


def test_explicit_tokenizer_reference_bundles_without_native_handles(tmp_path, monkeypatch):
  source = _module_import_plan().replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n  assert ifed.Tokenizer.__name__ == 'Tokenizer'",
  )
  _assert_reader(_dumped(tmp_path, monkeypatch, source), tmp_path)


@pytest.mark.parametrize("expression", [
  'getattr(ifed, attribute_name)',
  'vars(ifed)',
  'ifed.__dict__["MetricsBundle"]',
  '(lambda module: module.MetricsBundle)(ifed)',
  '(lambda module, name: module.MetricsBundle)(getattr(ifed, "metrics"), "unused")',
])
def test_dynamic_sdk_access_reports_callback_and_module(tmp_path, monkeypatch, expression):
  source = "attribute_name = 'MetricsBundle'\n" + _module_import_plan().replace(
    "ifed.MetricsBundle(scalars=", expression + "(scalars=",
  )
  with pytest.raises(ValueError) as caught:
    _dumped(tmp_path, monkeypatch, source)
  message = str(caught.value)
  assert "prepare callback 'plan_selfcontained.prepare'" in message
  assert "plan_selfcontained.py:" in message
  assert "ifed" in message
  assert "from ifed import" in message or "Import the required names explicitly" in message
  assert not (tmp_path / "callbacks.pkl").exists()


@pytest.mark.parametrize("capture, setup, expression", [
  ("default", "def make(sdk=ifed):\n  return sdk.Tokenizer", "make()"),
  ("keyword_default", "def make(*, sdk=ifed):\n  return sdk.Tokenizer", "make()"),
  ("class", "class Holder:\n  sdk = ifed", "Holder.sdk.Tokenizer"),
  ("instance", "class Holder:\n  pass\nholder = Holder()\nholder.sdk = ifed", "holder.sdk.Tokenizer"),
  ("dict", "SDK = {'module': ifed}", "SDK['module'].Tokenizer"),
  ("list", "SDK = [ifed]", "SDK[0].Tokenizer"),
  ("function_attribute", "def make():\n  pass\nmake.sdk = ifed", "make.sdk.Tokenizer"),
])
@pytest.mark.parametrize("static_reference", [False, True])
def test_uninspected_sdk_captures_are_rejected_even_when_namespace_is_known(
  tmp_path, monkeypatch, capture, setup, expression, static_reference,
):
  import cloudpickle

  # Put the unsupported capture in aggregate: with a static prepare reference,
  # the SDK namespace has already been pickled before this capture is reached.
  source = (_module_import_plan() if static_reference else "import ifed\n" + _PLAN)
  source = source.replace(
    "def aggregate(agent_states: list[AgentState]) -> AggrState:",
    setup + "\n\ndef aggregate(agent_states: list[AgentState]) -> AggrState:\n  " + expression,
  )
  bundle = tmp_path / "callbacks.pkl"
  bundle.write_bytes(b"previous bundle")
  registered = cloudpickle.list_registry_pickle_by_value()
  with pytest.raises(ValueError) as caught:
    _dumped(tmp_path, monkeypatch, source)
  assert "aggregate callback 'plan_selfcontained.aggregate'" in str(caught.value)
  assert "SDK module 'ifed' is captured outside" in str(caught.value)
  assert "from ifed import" in str(caught.value)
  assert bundle.read_bytes() == b"previous bundle"
  assert cloudpickle.list_registry_pickle_by_value() == registered


@pytest.mark.parametrize("default", [", sdk=ifed", ", *, sdk=ifed"])
def test_callback_sdk_defaults_are_rejected_after_another_callback_used_sdk(tmp_path, monkeypatch, default):
  source = _module_import_plan().replace(
    "agent_states: list[AgentState])", f"agent_states: list[AgentState]{default})",
  ).replace("ifed.aggregate_metrics(", "sdk.aggregate_metrics(")
  with pytest.raises(ValueError) as caught:
    _dumped(tmp_path, monkeypatch, source)
  assert "aggregate callback 'plan_selfcontained.aggregate'" in str(caught.value)
  assert "SDK module 'ifed' is captured outside" in str(caught.value)
  assert not (tmp_path / "callbacks.pkl").exists()


@pytest.mark.parametrize("expression", [
  "ifed.MetricsBundle",
  'getattr(ifed, "MetricsBundle")',
  'getattr(ifed, "metrics").MetricsBundle',
])
def test_extended_arguments_do_not_break_static_sdk_access(tmp_path, monkeypatch, expression):
  import dis
  import types

  # Exercise extended name and constant indices on every supported CPython.
  # The branch never runs, so the reader still executes all callback phases.
  padding = "\n".join(f"    server_state.attribute_{i} = 'value_{i}'" for i in range(300))
  source = _module_import_plan().replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n  if server_state.step < 0:\n" + padding,
  ).replace("ifed.MetricsBundle(scalars=", expression + "(scalars=")
  code = next(c for c in compile(source, "large_plan.py", "exec").co_consts
              if isinstance(c, types.CodeType) and c.co_name == "prepare")
  assert any(i.opname == "EXTENDED_ARG" for i in dis.get_instructions(code))
  _assert_reader(_dumped(tmp_path, monkeypatch, source), tmp_path)


@pytest.mark.parametrize("import_", ["import sdk_helpers", "from sdk_helpers import pool"])
def test_sdk_import_in_helper_module_has_actionable_packaging_behavior(tmp_path, monkeypatch, import_):
  (tmp_path / "sdk_helpers.py").write_text(
    "import ifed\ndef pool(states):\n  return ifed.aggregate_metrics(states)\n"
  )
  call = "sdk_helpers.pool" if import_ == "import sdk_helpers" else "pool"
  source = (import_ + "\n" + _PLAN).replace("aggregate_metrics([", call + "([").replace(
    "from ifed import MetricsBundle, aggregate_metrics", "from ifed import MetricsBundle",
  )
  try:
    if import_ == "import sdk_helpers":
      with pytest.raises(ValueError) as caught:
        _dumped(tmp_path, monkeypatch, source)
      message = str(caught.value)
      assert "aggregate callback 'plan_selfcontained.aggregate'" in message
      assert "helper module 'sdk_helpers'" in message
      assert "SDK module 'ifed'" in message
      assert "from sdk_helpers import" in message
      assert not (tmp_path / "callbacks.pkl").exists()
    else:
      _assert_reader(_dumped(tmp_path, monkeypatch, source), tmp_path)
  finally:
    sys.modules.pop("sdk_helpers", None)


def test_unpicklable_sdk_attribute_reports_the_captured_module(tmp_path, monkeypatch):
  import threading
  import ifed

  monkeypatch.setattr(ifed, "bad_lock", threading.Lock(), raising=False)
  source = _module_import_plan().replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n  ifed.bad_lock.locked()",
  )
  with pytest.raises(ValueError) as caught:
    _dumped(tmp_path, monkeypatch, source)
  assert "prepare callback 'plan_selfcontained.prepare'" in str(caught.value)
  assert "captured modules: ifed" in str(caught.value)
  assert "cannot pickle" in str(caught.value)
  assert isinstance(caught.value.__cause__, TypeError)


@pytest.mark.parametrize("phase, signature", [
  ("prepare", "def prepare(server_state: ServerState):"),
  ("aggregate", "def aggregate(agent_states: list[AgentState]) -> AggrState:"),
  ("finalize", "def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:"),
])
def test_unpicklable_dependency_names_phase_callback_and_module(tmp_path, monkeypatch, phase, signature):
  import cloudpickle

  (tmp_path / "broken_support.py").write_text("from threading import Lock\nlock = Lock()\n")
  source = "import broken_support\n" + _PLAN.replace(signature, signature + "\n  broken_support.lock.locked()")
  # A failed compile must neither truncate an existing bundle nor alter registrations.
  bundle = tmp_path / "callbacks.pkl"
  bundle.write_bytes(b"previous bundle")
  registered = cloudpickle.list_registry_pickle_by_value()
  try:
    with pytest.raises(ValueError) as caught:
      _dumped(tmp_path, monkeypatch, source)
    message = str(caught.value)
    assert f"{phase} callback 'plan_selfcontained.{phase}'" in message
    assert "plan_selfcontained.py:" in message
    assert "broken_support" in message
    assert "cannot pickle" in message
    assert isinstance(caught.value.__cause__, TypeError)
    assert bundle.read_bytes() == b"previous bundle"
    assert cloudpickle.list_registry_pickle_by_value() == registered
  finally:
    sys.modules.pop("broken_support", None)


def test_success_preserves_existing_pickle_registrations(tmp_path, monkeypatch):
  import cloudpickle
  import ifed.metrics

  previous = cloudpickle.list_registry_pickle_by_value()
  cloudpickle.register_pickle_by_value(ifed.metrics)
  try:
    registered = cloudpickle.list_registry_pickle_by_value()
    _dumped(tmp_path, monkeypatch, _module_import_plan())
    assert cloudpickle.list_registry_pickle_by_value() == registered
  finally:
    if "ifed.metrics" not in previous:
      cloudpickle.unregister_pickle_by_value(ifed.metrics)


def test_module_attributes_cannot_bypass_client_only_rejection(tmp_path, monkeypatch):
  from ifed.remote import _auth

  source = _module_import_plan().replace(
    "def prepare(server_state: ServerState):",
    "def prepare(server_state: ServerState):\n  ifed.remote._auth._refresh({})",
  )
  with pytest.raises(ValueError, match="Cannot bundle client-only module 'ifed.remote'"):
    _dumped(tmp_path, monkeypatch, source)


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


@pytest.mark.parametrize("module_name", ["ifed.task", "ifed._progress", "ifed.cli"])
def test_stateful_sdk_module_capture_reports_direct_import_remedy(tmp_path, module_name):
  import cloudpickle
  import importlib

  module = importlib.import_module(module_name)

  def callback(*args):
    return module

  path = tmp_path / "callbacks.pkl"
  registered = cloudpickle.list_registry_pickle_by_value()
  with pytest.raises(ValueError, match="uses SDK module.*dynamically"):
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
  _assert_reader(bundle, tmp_path)
  assert Metrics.track_avg.__globals__ is original_globals


def test_module_attributes_work_with_remote_loaded_and_preserve_registrations(tmp_path, monkeypatch):
  import cloudpickle
  import ifed
  import ifed.remote

  registered = cloudpickle.list_registry_pickle_by_value()
  bundle = _dumped(tmp_path, monkeypatch, _module_import_plan())
  assert cloudpickle.list_registry_pickle_by_value() == registered
  assert ifed.remote is sys.modules["ifed.remote"]
  _assert_reader(bundle, tmp_path)
  verify(str(bundle))
