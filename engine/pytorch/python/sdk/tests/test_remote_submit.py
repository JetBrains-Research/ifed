import hashlib
from concurrent.futures import CancelledError, Future, ThreadPoolExecutor, as_completed, wait
import html
import http.server
import importlib.util
import io
import json
import os
import re
import shutil
import sys
import tempfile
import threading
import urllib.parse
import zipfile

import pytest

from ifed.compiler.codec import save_state
from ifed.remote import Session, Task, TaskFailed
from ifed.remote import _client, _spec
from ifed.task import FederatedDataset, FederatedDatastore, Plan, LocalDatastore, session, submit
from ifed.remote._http import Driver

_PLAN_MODULE_NAME = "remote_submit_plan"

_PLAN_SOURCE = '''
from typing import Dict, NamedTuple, Optional

import torch
import torch.nn as nn

from ifed import Dataset, FederatedModel, Flow, Float, Integer, Optimizer, dump_params, load_params


class Iris(Dataset):
  sepal_length = Float()
  species = Integer()


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class ServerState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class TinyModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1)), batch_size=4)
    torch.manual_seed(0)
    self.fc = nn.Linear(1, 2)

  def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
    return iris.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc(data["sepal_length"].unsqueeze(1))

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data["species"].long())

  def load(self, state: AgentState) -> None:
    load_params(state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params())


class ComplexModel(TinyModel):
  def __init__(self):
    super().__init__()
    self.register_buffer("extra", torch.ones(1, dtype=torch.complex128))


class DoubleModel(TinyModel):
  def __init__(self):
    super().__init__()
    self.double()


# no load()/dump(): analyze() rejects this before the expensive torch.jit.script step
class BrokenModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.1)), batch_size=1)


def init() -> ServerState:
  return ServerState(params=None)


def prepare(server_state: ServerState):
  return AgentState(params=server_state.params), ServerState(params=server_state.params)


def aggregate(states: list[AgentState]) -> AgentState:
  return states[0]


def finalize(aggr: AgentState, inter: ServerState) -> ServerState:
  return ServerState(params=aggr.params)
'''


@pytest.fixture(scope="module")
def plan(tmp_path_factory):
  directory = tmp_path_factory.mktemp("remote_submit_plan")
  path = directory / f"{_PLAN_MODULE_NAME}.py"
  path.write_text(_PLAN_SOURCE)
  sys.path.insert(0, str(directory))
  spec = importlib.util.spec_from_file_location(_PLAN_MODULE_NAME, str(path))
  module = importlib.util.module_from_spec(spec)
  sys.modules[_PLAN_MODULE_NAME] = module
  spec.loader.exec_module(module)
  try:
    yield module
  finally:
    sys.modules.pop(_PLAN_MODULE_NAME, None)
    sys.path.remove(str(directory))


def _dummy_prepare(state):
  """Stands in for plan.prepare in tests that never call Task._decode()."""
  return state, state


class _DriverStub:
  """The driver/v1 endpoints, plus a PUT/GET artifact store pointing back at itself."""

  _STATUS_RE = re.compile(r"^/driver/v1/tasks/([^/:]+)$")
  _CANCEL_RE = re.compile(r"^/driver/v1/tasks/([^/:]+):cancel$")
  _FINISH_RE = re.compile(r"^/driver/v1/tasks/([^/:]+):finish$")
  _ITERATIONS_RE = re.compile(r"^/driver/v1/tasks/([^/:]+)/iterations$")
  _ITERATION_RE = re.compile(r"^/driver/v1/tasks/([^/:]+)/iterations/(\d+)$")
  _ITERATION_CANCEL_RE = re.compile(r"^/driver/v1/tasks/([^/:]+)/iterations/(\d+):cancel$")

  def __init__(self):
    self.requests = []
    self.validate_bodies = []
    self.create_bodies = []
    self.cancel_calls = []
    self.finish_calls = []
    self.finish_status = 200
    self.finish_response = None
    self.status_queue = []
    self.status_calls = 0
    self.artifacts = {}
    self.last_uploads = {}
    self.create_response = {"taskId": "task-stub", "result": None, "error": None}
    self.attachment_response = None
    self.create_status = 200
    self.cancel_response = {"taskId": "task-stub", "result": None, "error": None, "cancelled": True}
    # Iteration state: a test pre-seeds a record to script an outcome, or lets POST invent one.
    self.iteration_specs = []
    self.iteration_records = {}
    self.iteration_cancels = []
    self.iteration_conflicts = 0
    self._upload_seq = 0
    self._status_index = 0
    stub = self

    class Handler(http.server.BaseHTTPRequestHandler):
      def _handle(self):
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b""
        parsed = urllib.parse.urlsplit(self.path)
        stub.requests.append({"method": self.command, "path": self.path})
        status, body = stub._route(self.command, parsed, raw)
        payload = body if isinstance(body, bytes) else json.dumps(body).encode("utf-8")
        self.send_response(status)
        self.end_headers()
        self.wfile.write(payload)

      def do_GET(self):
        self._handle()

      def do_POST(self):
        self._handle()

      def do_PUT(self):
        self._handle()

      def log_message(self, *args):
        pass

    self._httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
    self._thread = threading.Thread(target=self._httpd.serve_forever, daemon=True)
    self._thread.start()

  @property
  def endpoint(self):
    return f"http://127.0.0.1:{self._httpd.server_port}"

  def close(self):
    self._httpd.shutdown()
    self._httpd.server_close()
    self._thread.join(timeout=2)

  def _route(self, method, parsed, raw):
    path = parsed.path
    query = urllib.parse.parse_qs(parsed.query)

    if method == "POST" and path == "/driver/v1/tasks:validate":
      self.validate_bodies.append(json.loads(raw))
      return 200, {}

    if method == "POST" and path == "/driver/v1/tasks":
      self.create_bodies.append(json.loads(raw))
      return self.create_status, self.create_response

    if method == "GET" and path == "/driver/v1/uploads":
      self._upload_seq += 1
      uploads = {}
      for name in query.get("target", []):
        target_path = f"uploads/{self._upload_seq}/{name}"
        uploads[name] = {"path": target_path, "uploadUri": f"{target_path}?sig=stub"}
      self.last_uploads = uploads
      return 200, {"storage": {"type": "Http", "endpoint": self.endpoint}, "uploads": uploads}

    if method == "GET" and path.endswith("/attachment"):
      return (200, self.attachment_response) if self.attachment_response else (404, {})

    cancel_match = self._CANCEL_RE.match(path)
    if method == "POST" and cancel_match:
      self.cancel_calls.append((cancel_match.group(1), json.loads(raw)))
      return 200, self.cancel_response

    finish_match = self._FINISH_RE.match(path)
    if method == "POST" and finish_match:
      spec = json.loads(raw)
      self.finish_calls.append((finish_match.group(1), spec))
      record = self.iteration_records.get(spec["afterIteration"])
      body = self.finish_response or {
        "taskId": finish_match.group(1), "cancelled": False,
        "result": {"storage": record["storage"], "targetState": record["targetState"]},
      }
      return self.finish_status, body

    iterations_match = self._ITERATIONS_RE.match(path)
    if iterations_match and method == "POST":
      return self._request_iteration(json.loads(raw))
    if iterations_match and method == "GET":
      start = int(query.get("from", ["1"])[0])
      limit = int(query.get("limit", ["100"])[0])
      records = [self.iteration_records[n] for n in sorted(self.iteration_records) if n >= start]
      return 200, records[:limit]

    iteration_match = self._ITERATION_RE.match(path)
    if iteration_match and method == "GET":
      return self._iteration(int(iteration_match.group(2)))

    iteration_cancel_match = self._ITERATION_CANCEL_RE.match(path)
    if iteration_cancel_match and method == "POST":
      number = int(iteration_cancel_match.group(2))
      self.iteration_cancels.append(number)
      record = self.iteration_records.get(number)
      if record is not None and not (record.get("targetState") or record.get("error")):
        record["error"] = "cancelled by client"
      return self._iteration(number)

    status_match = self._STATUS_RE.match(path)
    if method == "GET" and status_match:
      self.status_calls += 1
      return 200, self._next_status()

    key = path.lstrip("/")
    if method == "PUT":
      self.artifacts[key] = raw
      return 200, b""
    if method == "GET" and key in self.artifacts:
      return 200, self.artifacts[key]

    return 404, {"error": f"stub has no route for {method} {path}"}

  def _request_iteration(self, spec):
    self.iteration_specs.append(spec)
    if self.iteration_conflicts > 0:
      self.iteration_conflicts -= 1
      return 409, {"error": "nothing changed"}
    number = spec["afterIteration"] + 1
    record = self.iteration_records.get(number)
    if record is None:
      record = self.succeeded(number, spec["sourceState"])
      self.iteration_records[number] = record
    return 200, record

  def _iteration(self, number):
    record = self.iteration_records.get(number)
    if record is None:
      return 404, {"error": f"iteration {number} not found"}
    return 200, record

  def succeeded(self, number, source):
    """The default outcome: the iteration echoes its source state back as the target."""
    return {
      "iterationNumber": number,
      "storage": {"type": "Http", "endpoint": self.endpoint},
      "sourceChecksum": source["checksum"],
      "targetState": dict(source),
      "error": None,
    }

  def _next_status(self):
    if not self.status_queue:
      return {"taskId": "task-stub", "result": None, "error": None}
    index = min(self._status_index, len(self.status_queue) - 1)
    entry = self.status_queue[index]
    self._status_index += 1
    return entry() if callable(entry) else entry


@pytest.fixture
def stub():
  server = _DriverStub()
  yield server
  server.close()


_PLAN_FIELDS = ("model", "init", "prepare", "aggregate", "finalize", "input_dir")
_SUBMIT_ARGS = ("iterations", "metrics", "metrics_project", "keep", "cancel_on_exit", "attach_to", "progress")


def _submit(plan, stub, **overrides):
  """submit() against plan.TinyModel and stub; an override names a Plan, datastore or submit() field."""
  fields = dict(
    model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
    aggregate=plan.aggregate, finalize=plan.finalize,
  )
  store = {"server": stub.endpoint}
  kwargs = {}
  for name, value in overrides.items():
    target = fields if name in _PLAN_FIELDS else kwargs if name in _SUBMIT_ARGS else store
    target[name] = value
  return submit(Plan(**fields), FederatedDatastore(**store), **kwargs)


# --- the full happy path: validate -> compile -> zip -> upload -> create -> poll -> download -> decode ---

@pytest.fixture(scope="module")
def happy(plan):
  stub = _DriverStub()
  stub.create_response = {
    "taskId": "task-happy", "result": None, "error": None,
    "taskUrl": "https://ui.example/tasks/task-happy",
    "metricsUrl": "https://metrics.example/task-happy",
  }
  task = _submit(plan, stub, iterations=3)
  state_path = stub.last_uploads["init_state.pt"]["path"]
  state_bytes = stub.artifacts[state_path]
  stub.status_queue.append({
    "taskId": "task-happy", "error": None, "cancelled": False,
    "result": {
      "storage": {"type": "Http", "endpoint": stub.endpoint},
      "targetState": {"path": state_path, "checksum": hashlib.sha256(state_bytes).hexdigest()},
    },
  })
  try:
    yield stub, task
  finally:
    stub.close()


def test_happy_path_validate_is_first_and_uses_empty_refs_with_no_dataset_policy(happy):
  stub, _ = happy
  assert stub.requests[0]["method"] == "POST"
  assert stub.requests[0]["path"] == "/driver/v1/tasks:validate"
  body = stub.validate_bodies[0]
  assert body["computation"]["serverPlan"] == _spec.EMPTY_REF
  assert body["computation"]["agentPlan"] == _spec.EMPTY_REF
  assert body["computation"]["sourceState"] == _spec.EMPTY_REF
  assert body["computation"]["policy"]["dataAvailability"] == []


def test_the_stores_assignment_separation_reaches_the_policy(plan, stub):
  _submit(plan, stub, assign_delta=1)
  for body in (stub.validate_bodies[0], stub.create_bodies[0]):
    assert body["computation"]["policy"]["assignSeparation"] == {"iterationDelta": 1}


def test_happy_path_agent_bundle_is_exactly_model_and_config_at_the_zip_root(happy):
  stub, _ = happy
  agent_path = stub.last_uploads["agent_plan.pt"]["path"]
  with zipfile.ZipFile(io.BytesIO(stub.artifacts[agent_path])) as bundle:
    assert bundle.namelist() == ["model.pt", "config.json"]


def test_happy_path_server_bundle_is_flat_and_contains_callbacks(happy):
  stub, _ = happy
  server_path = stub.last_uploads["server_plan.pt"]["path"]
  with zipfile.ZipFile(io.BytesIO(stub.artifacts[server_path])) as bundle:
    names = bundle.namelist()
    assert "callbacks.pkl" in names
    assert all("/" not in name for name in names)


def test_happy_path_create_task_refs_use_the_upload_path_and_checksum_the_received_bytes(happy):
  stub, _ = happy
  refs = stub.create_bodies[0]["computation"]
  for key, name in (
    ("serverPlan", "server_plan.pt"), ("agentPlan", "agent_plan.pt"), ("sourceState", "init_state.pt"),
  ):
    path = stub.last_uploads[name]["path"]
    assert refs[key]["path"] == path
    assert "?" not in refs[key]["path"]
    assert refs[key]["checksum"] == hashlib.sha256(stub.artifacts[path]).hexdigest()


def test_happy_path_result_decodes_the_server_state_named_tuple_and_is_cached(happy, plan):
  _, task = happy
  result = task.result()
  assert result == plan.ServerState(params=None)
  assert task.result() is result


# --- local validation runs before any network call ---

def test_submit_rejects_iterations_below_one_without_any_network_call(plan, stub):
  with pytest.raises(ValueError, match="iterations"):
    _submit(plan, stub, iterations=0)
  assert stub.requests == []


def test_submit_rejects_a_malformed_runtime_version_without_any_network_call(plan, stub):
  with pytest.raises(ValueError, match="garbage"):
    _submit(plan, stub, runtime_version="garbage")
  assert stub.requests == []


def test_submit_rejects_a_negative_min_count_without_any_network_call(plan, stub):
  with pytest.raises(ValueError, match="minCount"):
    _submit(plan, stub, datasets=[FederatedDataset(name="Iris", min_count=-1)])
  assert stub.requests == []


def test_submit_rejects_a_slice_above_the_max_without_any_network_call(plan, stub):
  with pytest.raises(ValueError, match="10000000"):
    _submit(plan, stub, datasets=[FederatedDataset(name="Iris", slice=10_000_001)])
  assert stub.requests == []


def test_plan_requires_init(plan):
  with pytest.raises(ValueError, match="init"):
    Plan(model=plan.TinyModel, prepare=plan.prepare, aggregate=plan.aggregate,
         finalize=plan.finalize)


def test_plan_with_only_prepare_names_the_missing_aggregate_and_finalize(plan):
  with pytest.raises(ValueError) as excinfo:
    Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare)
  message = str(excinfo.value)
  assert "aggregate" in message and "finalize" in message


def test_plan_with_only_aggregate_names_the_missing_prepare_and_finalize(plan):
  with pytest.raises(ValueError) as excinfo:
    Plan(model=plan.TinyModel, init=plan.init, aggregate=plan.aggregate)
  message = str(excinfo.value)
  assert "prepare" in message and "finalize" in message


# --- unknown dataset name: caught after compiling (needs config.json's schema), before upload ---

def test_submit_rejects_an_unknown_dataset_name_after_compiling_but_uploads_nothing(plan, stub):
  with pytest.raises(ValueError) as excinfo:
    _submit(plan, stub, datasets=[FederatedDataset(name="Bogus")])
  message = str(excinfo.value)
  assert "Bogus" in message and "Iris" in message
  assert stub.artifacts == {}
  assert stub.create_bodies == []
  assert len(stub.validate_bodies) == 1


@pytest.mark.parametrize("gpu,backend", [(None, None), (True, None), (True, "mps")])
def test_incompatible_gpu_dtype_is_rejected_before_upload_and_creation(plan, stub, gpu, backend):
  with pytest.raises(ValueError, match="extra.*complex128"):
    _submit(plan, stub, model=plan.ComplexModel, gpu=gpu, gpu_device=backend)
  assert stub.artifacts == {}
  assert stub.create_bodies == []


@pytest.mark.parametrize("options,required", [
  ({"gpu": True}, {"gpu": True}),
  ({"gpu_device": "mps"}, {"gpu": True, "gpuDevice": "mps"}),
  ({"gpu": False}, {"gpu": False}),
  ({"gpu_device": "cuda"}, {"gpu": True, "gpuDevice": "cuda"}),
])
def test_explicit_compatible_backend_preserves_requirements(plan, stub, options, required):
  with _submit(plan, stub, model=plan.DoubleModel, **options):
    actual = stub.create_bodies[0]["computation"]["policy"]["require"]
    for key, value in required.items():
      assert actual[key] == value


def test_generic_gpu_submission_does_not_silently_narrow_backend(plan, stub):
  with _submit(plan, stub, gpu=True):
    required = stub.create_bodies[0]["computation"]["policy"]["require"]
    assert required["gpu"] is True
    assert "gpuDevice" not in required


# --- submission failure recovery and scratch cleanup ---

# Compiler's own dryrun mkdtemp self-cleans already, so pick the ifed-submit- dir, not the last one.
def _scratch_dir(created):
  [scratch] = [path for path in created if os.path.basename(path).startswith("ifed-submit-")]
  return scratch


@pytest.fixture
def mkdtemp_spy(monkeypatch):
  created = []
  real_mkdtemp = tempfile.mkdtemp

  def spy(*args, **kwargs):
    path = real_mkdtemp(*args, **kwargs)
    created.append(path)
    return path

  monkeypatch.setattr(tempfile, "mkdtemp", spy)
  return created


@pytest.mark.parametrize("keep", [True, False])
def test_submit_failure_after_compiling_respects_keep_for_the_scratch_dir(plan, stub, mkdtemp_spy, keep):
  with pytest.raises(Exception):
    _submit(plan, stub, model=plan.BrokenModel, keep=keep)
  scratch = _scratch_dir(mkdtemp_spy)
  assert os.path.isdir(scratch) is keep
  if keep:
    shutil.rmtree(scratch, ignore_errors=True)


@pytest.mark.parametrize("opener, failure_point, keep", [
  (submit, "handle", False),
  (session, "interrupt", False),
  (session, "handle", True),
  (submit, "interrupt", True),
])
def test_failure_after_creation_preserves_recovery_details(
  plan, stub, mkdtemp_spy, monkeypatch, opener, failure_point, keep,
):
  task_id = stub.create_response["taskId"]
  stub.create_response["taskUrl"] = "https://example.test/task/" + task_id
  failure = KeyboardInterrupt() if failure_point == "interrupt" else BrokenPipeError("Output pipe closed")
  if hasattr(failure, "add_note"):
    failure.add_note("Existing context")

  def fail_handle(**kwargs):
    raise failure

  monkeypatch.setattr(_client, "Session" if opener is session else "Task", fail_handle)
  local_plan = Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
                    aggregate=plan.aggregate, finalize=plan.finalize)
  with pytest.raises(type(failure)) as caught:
    opener(local_plan, FederatedDatastore(server=stub.endpoint), keep=keep)
  assert caught.value is failure
  assert failure.task_id == task_id
  assert failure.server == stub.endpoint
  if hasattr(failure, "add_note"):
    assert failure.__notes__[0] == "Existing context"
    assert f"ifed.{opener.__name__}(" in failure.__notes__[-1]
    assert f"attach_to={task_id!r}" in failure.__notes__[-1]
    assert stub.endpoint in failure.__notes__[-1]
  assert len(stub.create_bodies) == 1
  assert stub.cancel_calls == []
  scratch = _scratch_dir(mkdtemp_spy)
  assert os.path.isdir(scratch) is keep
  if keep:
    shutil.rmtree(scratch)


def test_rejected_creation_does_not_claim_a_task_was_created(plan, stub, mkdtemp_spy):
  from ifed.errors import DriverError

  stub.create_status = 400
  with pytest.raises(DriverError) as caught:
    _submit(plan, stub)
  assert not hasattr(caught.value, "task_id")
  assert not hasattr(caught.value, "server")
  assert not getattr(caught.value, "__notes__", [])
  assert len(stub.create_bodies) == 1
  assert not os.path.exists(_scratch_dir(mkdtemp_spy))


# --- Task.close()/keep=/context manager: the same code regardless of how the Task was built ---

def test_close_removes_the_scratch_dir_when_keep_is_false(stub, tmp_path):
  work_dir = tmp_path / "scratch"
  work_dir.mkdir()
  task = Task(task_id="t1", driver=Driver(stub.endpoint), work_dir=str(work_dir), prepare=_dummy_prepare)
  task.close()
  assert not work_dir.exists()


def test_close_preserves_the_scratch_dir_when_keep_is_true(stub, tmp_path):
  work_dir = tmp_path / "scratch"
  work_dir.mkdir()
  task = Task(
    task_id="t2", driver=Driver(stub.endpoint), work_dir=str(work_dir), prepare=_dummy_prepare, keep=True,
  )
  task.close()
  assert work_dir.exists()


def test_task_as_a_context_manager_cleans_up_on_exit(stub, tmp_path):
  work_dir = tmp_path / "scratch"
  work_dir.mkdir()
  with Task(task_id="t3", driver=Driver(stub.endpoint), work_dir=str(work_dir), prepare=_dummy_prepare) as task:
    assert task.work_dir == str(work_dir)
    assert work_dir.exists()
  assert not work_dir.exists()


@pytest.mark.parametrize("kwargs,should_cancel", [({}, True), ({"cancel_on_exit": True}, True),
                                                  ({"cancel_on_exit": False}, False)])
def test_submit_controls_cancellation_when_wait_times_out(plan, stub, kwargs, should_cancel):
  with pytest.raises(TimeoutError, match="stopped waiting for task") as error:
    with _submit(plan, stub, **kwargs) as task:
      task.wait(timeout=0, poll=0)
  assert task.task_id in str(error.value)
  assert "still running" not in str(error.value)
  assert stub.cancel_calls == ([(task.task_id, {"force": False})] if should_cancel else [])
  assert not os.path.exists(task.work_dir)


@pytest.mark.parametrize("value", [None, 0, 1, "false"])
def test_submit_rejects_non_boolean_cancel_on_exit_before_remote_requests(plan, stub, value):
  with pytest.raises(TypeError, match="cancel_on_exit"):
    _submit(plan, stub, cancel_on_exit=value)
  assert stub.requests == []


@pytest.mark.parametrize("keep", [False, True])
def test_close_without_cancellation_only_cleans_local_files(stub, tmp_path, keep):
  work_dir = tmp_path / "scratch"
  work_dir.mkdir()
  task = Task(task_id="detached", driver=Driver(stub.endpoint), work_dir=str(work_dir),
              prepare=_dummy_prepare, keep=keep, cancel_on_exit=False)
  task.close()
  task.close()
  assert stub.requests == []
  assert work_dir.exists() is keep


def test_submitted_task_can_finish_and_return_its_result_after_context_exit(plan, stub):
  with _submit(plan, stub, cancel_on_exit=False) as task:
    pass
  assert not os.path.exists(task.work_dir)
  assert stub.cancel_calls == []
  ref = stub.last_uploads["init_state.pt"]
  content = stub.artifacts[ref["path"]]
  stub.status_queue.append({
    "taskId": task.task_id, "error": None, "cancelled": False,
    "result": {"storage": {"type": "Http", "endpoint": stub.endpoint},
               "targetState": {"path": ref["path"], "checksum": hashlib.sha256(content).hexdigest()}},
  })
  task.wait()
  assert task.result() == plan.ServerState(params=None)
  assert stub.cancel_calls == []


def test_result_returns_the_decoded_state_and_still_works_after_close(plan, stub, tmp_path):
  state_path_on_disk = tmp_path / "state.pt"
  save_state(plan.ServerState(params=None), str(state_path_on_disk))
  content = state_path_on_disk.read_bytes()
  key = "results/state.pt"
  stub.artifacts[key] = content
  stub.status_queue.append({
    "taskId": "t4", "error": None, "cancelled": False,
    "result": {
      "storage": {"type": "Http", "endpoint": stub.endpoint},
      "targetState": {"path": key, "checksum": hashlib.sha256(content).hexdigest()},
    },
  })
  work_dir = tmp_path / "scratch"
  work_dir.mkdir()
  task = Task(task_id="t4", driver=Driver(stub.endpoint), work_dir=str(work_dir), prepare=plan.prepare)

  result = task.result()
  assert result == plan.ServerState(params=None)

  task.close()
  assert not work_dir.exists()
  assert task.result() is result


# --- wait(): polls until finished, surfaces a failed task as TaskFailed ---

def test_wait_polls_until_the_task_finishes(stub, tmp_path):
  stub.status_queue.extend([
    {"taskId": "t5", "result": None, "error": None, "cancelled": False},
    {"taskId": "t5", "result": None, "error": None, "cancelled": False},
    {
      "taskId": "t5", "error": None, "cancelled": False,
      "result": {"storage": {"type": "Http", "endpoint": stub.endpoint}, "targetState": {"path": "x", "checksum": ""}},
    },
  ])
  task = Task(task_id="t5", driver=Driver(stub.endpoint), work_dir=str(tmp_path), prepare=_dummy_prepare, keep=True)
  assert task.wait(poll=0.01) is task
  assert stub.status_calls == 3


def test_wait_surfaces_a_failed_task_as_taskfailed(stub, tmp_path):
  stub.status_queue.append({"taskId": "t6", "result": None, "error": "boom", "cancelled": False})
  task = Task(task_id="t6", driver=Driver(stub.endpoint), work_dir=str(tmp_path), prepare=_dummy_prepare, keep=True)
  with pytest.raises(TaskFailed, match="boom"):
    task.wait(poll=0.01)


def test_wait_ends_the_progress_line_so_later_output_starts_fresh(stub, tmp_path, capsys):
  stub.status_queue.append({
    "taskId": "t6", "error": None, "cancelled": False,
    "progress": {"currentIteration": 3, "totalIterations": 3, "phase": "FINALIZE",
                 "percentage": 100},
    "result": {"storage": {"type": "Http", "endpoint": stub.endpoint},
               "targetState": {"path": "x", "checksum": ""}},
  })
  task = Task(task_id="t6", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True, progress=True)
  task.wait(poll=0.01)
  print("fc1.weight (16, 4)")
  out, err = capsys.readouterr()
  assert out == "fc1.weight (16, 4)\n"
  assert "Computation completed" in err
  assert err.endswith("\n")


def test_wait_ends_the_progress_line_even_when_the_task_failed(stub, tmp_path, capsys):
  stub.status_queue.append({"taskId": "t6", "result": None, "error": "boom", "cancelled": False,
                            "progress": {"currentIteration": 1, "totalIterations": 3,
                                         "phase": "PREPARE", "percentage": 10}})
  task = Task(task_id="t6", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True, progress=True)
  with pytest.raises(TaskFailed):
    task.wait(poll=0.01)
  out, err = capsys.readouterr()
  assert out == ""
  assert "Failed" in err
  assert err.endswith("\n")


# --- cancel(): posts to the right path with the force flag in the body ---

@pytest.mark.parametrize("cancel_on_exit", [True, False])
def test_cancel_posts_to_the_task_specific_path_with_the_force_flag(stub, tmp_path, cancel_on_exit):
  stub.cancel_response = {"taskId": "t7", "result": None, "error": None, "cancelled": True}
  task = Task(task_id="t7", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True, cancel_on_exit=cancel_on_exit)
  result = task.cancel(force=True)
  assert result == stub.cancel_response
  [(task_id, body)] = stub.cancel_calls
  assert task_id == "t7"
  assert body == {"force": True}


# --- resolve_server(): CLI aliases pass through, everything else needs a scheme ---

def test_resolve_server_maps_the_prod_alias_to_its_literal_url():
  assert _client.resolve_server("prod") == "https://ifed.jbf.app"


def test_resolve_server_maps_the_stgn_alias_to_its_literal_url():
  assert _client.resolve_server("stgn") == "https://stgn.ifed.jbf.app"


def test_resolve_server_passes_a_bare_url_through_unchanged():
  assert _client.resolve_server("https://custom.example:8443") == "https://custom.example:8443"


def test_resolve_server_rejects_an_unknown_alias():
  with pytest.raises(ValueError, match="Unknown server"):
    _client.resolve_server("bogus")


def test_resolve_server_rejects_simulation():
  with pytest.raises(ValueError, match="simulation"):
    _client.resolve_server("simulation")


# --- Task._repr_html_(): rendered from the last cached status, only http(s) becomes a link ---

def test_repr_html_renders_an_https_url_as_a_clickable_anchor(tmp_path):
  task = Task(task_id="t1", driver=None, work_dir=str(tmp_path), prepare=None, url="https://ui.example/tasks/t1")
  rendered = task._repr_html_()
  assert '<a href="https://ui.example/tasks/t1" target="_blank">workflow</a>' in rendered


def test_repr_html_gives_a_javascript_url_no_href(tmp_path):
  raw = "javascript:alert(1)"
  task = Task(task_id="t2", driver=None, work_dir=str(tmp_path), prepare=None, url=raw)
  rendered = task._repr_html_()
  assert "href" not in rendered
  assert f"workflow: {html.escape(raw, quote=True)}" in rendered


def test_repr_html_gives_a_data_url_no_href(tmp_path):
  raw = "data:text/html,<script>1</script>"
  task = Task(task_id="t3", driver=None, work_dir=str(tmp_path), prepare=None, metrics_url=raw)
  rendered = task._repr_html_()
  assert "href" not in rendered
  assert f"metrics: {html.escape(raw, quote=True)}" in rendered


def test_repr_html_escapes_html_metacharacters_in_the_task_id_and_url(tmp_path):
  raw_id = "<script>alert(1)</script>"
  raw_url = 'https://ui.example/x?a=1&b="2"'
  task = Task(task_id=raw_id, driver=None, work_dir=str(tmp_path), prepare=None, url=raw_url)
  rendered = task._repr_html_()
  assert raw_id not in rendered
  assert html.escape(raw_id) in rendered
  assert f'href="{html.escape(raw_url, quote=True)}"' in rendered


def test_repr_html_still_shows_the_progress_line_from_the_last_status(tmp_path):
  task = Task(task_id="t5", driver=None, work_dir=str(tmp_path), prepare=None)
  task._last_status = {
    "progress": {
      "currentIteration": 2, "totalIterations": 5, "phase": "FEDERATE",
      "submissionsReceived": 3, "submissionsExpected": 10, "percentage": 40,
    }
  }
  rendered = task._repr_html_()
  assert "iteration 2/5 FEDERATE [3/10] 40%" in rendered


# --- close()/__exit__ stop the remote task, not just the scratch dir ---

def test_close_cancels_a_task_that_has_not_finished(stub, tmp_path):
  task = Task(task_id="t8", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True)
  task.close()
  assert stub.cancel_calls == [("t8", {"force": False})]


def test_close_twice_cancels_once(stub, tmp_path):
  task = Task(task_id="t9", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True)
  task.close()
  task.close()
  assert len(stub.cancel_calls) == 1


def test_close_does_not_cancel_a_task_already_known_to_be_finished(stub, tmp_path):
  stub.status_queue.append({
    "taskId": "t10", "error": None, "cancelled": False,
    "result": {"storage": {"type": "Http", "endpoint": stub.endpoint},
               "targetState": {"path": "x", "checksum": ""}},
  })
  task = Task(task_id="t10", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True)
  task.wait(poll=0.01)
  task.close()
  assert stub.cancel_calls == []


def test_exit_downgrades_a_failed_stop_to_a_warning_and_still_cleans_up(tmp_path):
  work_dir = tmp_path / "scratch"
  work_dir.mkdir()
  # A port nothing listens on: cancel() fails, and the exception must not escape __exit__.
  dead = Driver("http://127.0.0.1:1")
  with pytest.warns(UserWarning, match="could not stop task t11"):
    with Task(task_id="t11", driver=dead, work_dir=str(work_dir), prepare=_dummy_prepare):
      pass
  assert not work_dir.exists()


def test_exit_keeps_the_block_s_own_exception(stub, tmp_path):
  with pytest.raises(ZeroDivisionError):
    with Task(task_id="t12", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True):
      1 / 0
  assert stub.cancel_calls == [("t12", {"force": False})]


def test_auth_failure_during_close_preserves_original_exception(tmp_path, monkeypatch):
  from ifed.remote._auth import AuthError

  driver = Driver("http://example.test")

  def rejected(*args, **kwargs):
    raise AuthError("The server rejected the cached credentials.")

  monkeypatch.setattr(driver, "cancel", rejected)
  work_dir = tmp_path / "scratch"
  work_dir.mkdir()
  with pytest.warns(UserWarning, match="could not stop task t12"):
    with pytest.raises(ValueError, match="original failure"):
      with Task(task_id="t12", driver=driver, work_dir=str(work_dir), prepare=_dummy_prepare):
        raise ValueError("original failure")
  assert not work_dir.exists()


# --- session(): a client-driven task, created without a sourceState and stepped by the client ---

@pytest.fixture(scope="module")
def opened(plan):
  stub = _DriverStub()
  stub.create_response = {"taskId": "task-session", "result": None, "error": None}
  handle = session(
    Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
         aggregate=plan.aggregate, finalize=plan.finalize),
    FederatedDatastore(server=stub.endpoint),
  )
  try:
    yield stub, handle
  finally:
    stub.close()


def test_session_returns_a_session_handle(opened):
  _, handle = opened
  assert isinstance(handle, Session)
  assert handle.iteration == 0


def test_session_validates_and_creates_with_saved_source_state(opened):
  stub, _ = opened
  assert stub.validate_bodies[0]["computation"]["sourceState"] == _spec.EMPTY_REF
  assert stub.create_bodies[0]["computation"]["sourceState"]["path"] == stub.last_uploads["init_state.pt"]["path"]
  assert stub.create_bodies[0]["iterationCount"] == 0


def test_session_still_uploads_the_compiled_init_state(opened):
  stub, _ = opened
  assert "init_state.pt" in stub.last_uploads


def test_session_step_sends_the_init_state_and_decodes_what_the_iteration_produced(opened, plan):
  stub, handle = opened
  state = handle.step(None, poll=0.01).result()
  assert state == plan.ServerState(params=None)
  assert handle.iteration == 1
  assert handle.result() == state
  init_ref = stub.last_uploads["init_state.pt"]
  spec = stub.iteration_specs[0]
  assert spec["afterIteration"] == 0
  assert spec["sourceState"]["path"] == init_ref["path"]
  assert "cardinality" not in spec


# --- Session on its own, over a source artifact the stub already holds ---

@pytest.fixture
def source_ref(plan, stub, tmp_path):
  path = tmp_path / "source_state.pt"
  save_state(plan.ServerState(params=None), str(path))
  content = path.read_bytes()
  key = "uploads/0/source_state.pt"
  stub.artifacts[key] = content
  return {"path": key, "checksum": hashlib.sha256(content).hexdigest()}


def _session_handle(plan, stub, tmp_path, source_ref, task_id="s1", **kwargs):
  return Session(task_id=task_id, driver=Driver(stub.endpoint), work_dir=str(tmp_path),
                 prepare=plan.prepare, source=source_ref, initial_state=plan.ServerState(params=None), keep=True, **kwargs)


def test_session_step_passes_cardinality_through(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(None, cardinality=7, poll=0.01).result()
  assert stub.iteration_specs[0]["cardinality"] == 7


def test_session_second_step_continues_from_the_first_target(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(None, poll=0.01).result()
  handle.step(None, poll=0.01).result()
  first, second = stub.iteration_specs
  assert (first["afterIteration"], second["afterIteration"]) == (0, 1)
  assert second["sourceState"] == stub.iteration_records[1]["targetState"]
  assert handle.iteration == 2


def test_session_step_retries_the_identical_spec_after_a_conflict(plan, stub, tmp_path, source_ref):
  stub.iteration_conflicts = 2
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(None, poll=0.01).result()
  assert len(stub.iteration_specs) == 3
  assert stub.iteration_specs[0] == stub.iteration_specs[1] == stub.iteration_specs[2]


def test_session_step_gives_up_after_too_many_conflicts(plan, stub, tmp_path, source_ref):
  from ifed.remote._http import DriverError
  from ifed.remote import _task

  stub.iteration_conflicts = _task.CREATE_ATTEMPTS
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  with pytest.raises(DriverError) as excinfo:
    handle.step(None, poll=0.01).result()
  assert excinfo.value.status == 409


def test_session_step_raises_task_failed_when_the_iteration_fails_and_consumes_its_number(
  plan, stub, tmp_path, source_ref
):
  stub.iteration_records[1] = {
    "iterationNumber": 1, "storage": {"type": "Http", "endpoint": stub.endpoint},
    "sourceChecksum": source_ref["checksum"], "targetState": None, "error": "agents gone",
  }
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  with pytest.raises(TaskFailed, match="agents gone"):
    handle.step(None, poll=0.01).result()
  assert handle.iteration == 1
  handle.step(None, poll=0.01).result()
  assert stub.iteration_specs[-1]["afterIteration"] == 1


def test_session_step_spends_the_number_even_when_the_poll_fails(
  plan, stub, tmp_path, source_ref, monkeypatch
):
  from ifed.remote._http import DriverError

  handle = _session_handle(plan, stub, tmp_path, source_ref)

  def unreachable():
    raise DriverError("status poll failed", status=500)

  monkeypatch.setattr(handle, "status", unreachable)
  with pytest.raises(DriverError, match="status poll failed"):
    handle.step(None, poll=0.01).result()
  assert handle.iteration == 1
  monkeypatch.undo()
  handle.step(None, poll=0.01).result()
  assert stub.iteration_specs[-1]["afterIteration"] == 1


def test_session_step_rejects_a_source_checksum_it_did_not_upload(plan, stub, tmp_path, source_ref):
  stub.iteration_records[1] = {
    "iterationNumber": 1, "storage": {"type": "Http", "endpoint": stub.endpoint},
    "sourceChecksum": "deadbeef", "targetState": dict(source_ref), "error": None,
  }
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  with pytest.raises(TaskFailed, match="another client"):
    handle.step(None, poll=0.01).result()


def test_session_step_polls_until_the_iteration_finishes(plan, stub, tmp_path, source_ref):
  in_flight = {
    "iterationNumber": 1, "storage": {"type": "Http", "endpoint": stub.endpoint},
    "sourceChecksum": "", "targetState": None, "error": None,
  }
  stub.iteration_records[1] = in_flight
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  finished = stub.succeeded(1, source_ref)

  original = stub._iteration
  calls = []

  def once(number):
    calls.append(number)
    if len(calls) >= 3:
      stub.iteration_records[1] = finished
    return original(number)

  stub._iteration = once
  assert handle.step(None, poll=0.01).result() == plan.ServerState(params=None)
  assert len(calls) >= 3


def test_session_step_raises_when_the_task_itself_dies_under_the_iteration(
  plan, stub, tmp_path, source_ref
):
  stub.iteration_records[1] = {
    "iterationNumber": 1, "storage": {"type": "Http", "endpoint": stub.endpoint},
    "sourceChecksum": "", "targetState": None, "error": None,
  }
  stub.status_queue.append({"taskId": "s1", "result": None, "error": "worker lost",
                            "cancelled": False})
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  with pytest.raises(TaskFailed, match="worker lost"):
    handle.step(None, poll=0.01).result()


def test_session_step_cancels_the_iteration_it_gave_up_on(plan, stub, tmp_path, source_ref):
  stub.iteration_records[1] = {
    "iterationNumber": 1, "storage": {"type": "Http", "endpoint": stub.endpoint},
    "sourceChecksum": "", "targetState": None, "error": None,
  }
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  future = handle.step(poll=0.01)
  with pytest.raises(TimeoutError):
    future.result(timeout=0.05)
  assert stub.iteration_cancels == []
  assert future.cancel()
  assert future.cancelled()
  assert future.done()
  assert not future.running()
  assert wait([future], timeout=1).done == {future}
  assert list(as_completed([future], timeout=1)) == [future]
  with pytest.raises(CancelledError):
    future.result(timeout=5)
  assert stub.iteration_cancels == [1]
  # The task outlives the round, and the cancelled number is spent.
  assert stub.cancel_calls == []
  assert handle.iteration == 1
  handle.step(None, poll=0.01).result()
  assert stub.iteration_specs[-1]["afterIteration"] == 1


def test_session_step_uploads_a_state_the_caller_built(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  state = handle.step(plan.ServerState(params=None), poll=0.01).result()
  assert state == plan.ServerState(params=None)
  sent = stub.iteration_specs[0]["sourceState"]
  assert sent["path"] == stub.last_uploads["step_state.pt"]["path"]
  assert sent["checksum"] == hashlib.sha256(stub.artifacts[sent["path"]]).hexdigest()
  assert sent["path"] != source_ref["path"]


def test_session_step_defaults_to_current_state(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  assert handle.step().result() == plan.ServerState(params=None)


def test_session_step_re_uploads_a_state_it_returned_earlier(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  state = handle.step(None, poll=0.01).result()
  handle.step(state, poll=0.01).result()
  # An in-place edit of a returned state must reach the server, so passing one always uploads.
  assert stub.iteration_specs[1]["sourceState"]["path"] == stub.last_uploads["step_state.pt"]["path"]


def test_session_wait_refuses_because_the_task_never_finishes_on_its_own(
  plan, stub, tmp_path, source_ref
):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  with pytest.raises(ValueError, match="client-driven"):
    handle.wait()


def test_session_result_before_the_first_step_returns_initial_state(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  assert handle.result() == plan.ServerState(params=None)


def test_session_history_returns_the_records_oldest_first(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(None, poll=0.01).result()
  handle.step(None, poll=0.01).result()
  history = handle.history()
  assert [record["iterationNumber"] for record in history] == [1, 2]


def test_session_step_returns_a_state_that_landed_while_the_cancel_was_going_out(
  plan, stub, tmp_path, source_ref
):
  stub.iteration_records[1] = {
    "iterationNumber": 1, "storage": {"type": "Http", "endpoint": stub.endpoint},
    "sourceChecksum": "", "targetState": None, "error": None,
  }
  finished = stub.succeeded(1, source_ref)
  original = stub._iteration

  def flip(number):
    if stub.iteration_cancels:
      stub.iteration_records[1] = finished
    return original(number)

  stub._iteration = flip
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  # The round finished before the cancel landed, so its gradients are not thrown away.
  future = handle.step(poll=0.01)
  with pytest.raises(TimeoutError):
    future.result(timeout=0.05)
  assert not future.cancel()
  assert future.result(timeout=5) == plan.ServerState(params=None)
  assert stub.iteration_cancels == [1]
  handle.step(None, poll=0.01).result()
  assert stub.iteration_specs[-1]["sourceState"] == finished["targetState"]


def test_session_close_finishes_the_task(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref, task_id="s2")
  handle.step(None, poll=0.01).result()
  handle.close()
  assert stub.finish_calls == [("s2", {"afterIteration": 1})]
  assert stub.cancel_calls == []


def test_session_repr_shows_the_iteration(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(None, poll=0.01).result()
  assert "iteration=1" in repr(handle)


def test_remote_future_timeout_does_not_cancel_and_keeps_its_outcome(
  plan, stub, tmp_path, source_ref, notebook
):
  stub.iteration_records[1] = {"iterationNumber": 1}
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  with handle:
    future = handle.step(poll=0.01)
    assert isinstance(future, Future)
    with pytest.raises(TimeoutError):
      future.result(timeout=0.05)
    with pytest.raises(ValueError, match="already has an iteration"):
      handle.step()
    assert future.running()
    assert stub.iteration_cancels == stub.cancel_calls == []
    stub.iteration_records[1] = stub.succeeded(1, source_ref)
    first = future.result(timeout=5)
    assert "Iteration 1" in notebook.calls[-1][1]
    assert ">Completed</span>" in notebook.calls[-1][1]
    assert len([call for call in notebook.calls if call[0] == "display"]) == 1
    stub.iteration_records[2] = {"iterationNumber": 2, "error": "bad round"}
    failed = handle.step(poll=0.01)
    with pytest.raises(TaskFailed, match="bad round"):
      failed.result(timeout=5)
    with pytest.raises(TaskFailed, match="bad round"):
      handle.result()
    assert future.result() is first
    assert handle.step(poll=0.01).result(timeout=5) == first
    assert stub.iteration_specs[-1]["sourceState"] == stub.iteration_records[1]["targetState"]
    with pytest.raises(TaskFailed, match="bad round"):
      failed.result()


@pytest.mark.parametrize("cancel_on_exit", [True, False])
def test_remote_close_during_a_step(plan, stub, tmp_path, source_ref, cancel_on_exit):
  stub.iteration_records[1] = {"iterationNumber": 1}
  handle = _session_handle(plan, stub, tmp_path, source_ref, cancel_on_exit=cancel_on_exit)
  future = handle.step(poll=0.01)
  with pytest.raises(TimeoutError):
    future.result(timeout=0.05)
  handle.close()
  with pytest.raises(ValueError, match="closed"):
    handle.step()
  if cancel_on_exit:
    assert stub.cancel_calls == [("s1", {"force": False})]
    with pytest.raises(TaskFailed, match="closed"):
      future.result(timeout=5)
  else:
    assert stub.cancel_calls == []
    stub.iteration_records[1] = stub.succeeded(1, source_ref)
    assert future.result(timeout=5) == plan.ServerState(params=None)


@pytest.mark.parametrize("cancel_on_exit", [True, False])
def test_session_passes_cancel_on_exit_through_submission(plan, stub, cancel_on_exit):
  with session(
    Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
         aggregate=plan.aggregate, finalize=plan.finalize),
    FederatedDatastore(server=stub.endpoint), cancel_on_exit=cancel_on_exit,
  ) as handle:
    assert handle.result() == plan.ServerState(params=None)
  assert stub.cancel_calls == ([(handle.task_id, {"force": False})] if cancel_on_exit else [])


def test_successful_session_close_finishes_once_and_preserves_result(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  with handle:
    handle.step(poll=0.01).result(timeout=5)
    state = handle.step(poll=0.01).result(timeout=5)
  handle.close()
  assert stub.finish_calls == [("s1", {"afterIteration": 2})]
  assert stub.cancel_calls == []
  assert handle.result() is state
  assert handle._last_status["result"]["targetState"] == stub.iteration_records[2]["targetState"]
  with pytest.raises(ValueError, match="closed"):
    handle.step()


def test_successful_session_waits_for_confirmed_completion(plan, stub, tmp_path, source_ref):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(poll=0.01).result(timeout=5)
  stub.finish_response = {"taskId": "s1"}
  stub.status_queue = [{"taskId": "s1"}, {
    "taskId": "s1", "result": {"storage": stub.iteration_records[1]["storage"], "targetState": source_ref},
  }]
  stub._status_index = 0
  handle.close()
  assert handle._last_status.get("result")
  assert stub._status_index == 2
  assert stub.cancel_calls == []


@pytest.mark.parametrize("exception", [RuntimeError("client failed"), KeyboardInterrupt()])
def test_exceptional_session_exit_cancels_after_a_successful_step(plan, stub, tmp_path, source_ref, exception):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  with pytest.raises(type(exception)) as raised:
    with handle:
      handle.step(poll=0.01).result(timeout=5)
      raise exception
  assert raised.value is exception
  assert stub.finish_calls == []
  assert stub.cancel_calls == [("s1", {"force": False})]


@pytest.mark.parametrize("error", ["bad round", "cancelled by client"])
def test_unsuccessful_latest_step_cannot_finish_session(plan, stub, tmp_path, source_ref, error):
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(poll=0.01).result(timeout=5)
  stub.iteration_records[2] = {"iterationNumber": 2, "error": error}
  with pytest.raises(CancelledError if error == "cancelled by client" else TaskFailed):
    handle.step(poll=0.01).result(timeout=5)
  handle.close()
  assert stub.finish_calls == []
  assert stub.cancel_calls == [("s1", {"force": False})]


def test_detached_successful_session_does_not_finish_or_cancel(plan, stub, tmp_path, source_ref):
  with _session_handle(plan, stub, tmp_path, source_ref, cancel_on_exit=False) as handle:
    handle.step(poll=0.01).result(timeout=5)
  assert stub.finish_calls == stub.cancel_calls == []


def test_explicit_cancel_after_success_does_not_finish_on_close(plan, stub, tmp_path, source_ref):
  with _session_handle(plan, stub, tmp_path, source_ref) as handle:
    handle.step(poll=0.01).result(timeout=5)
    handle.cancel()
  assert stub.finish_calls == []
  assert len(stub.cancel_calls) == 1


@pytest.mark.parametrize("status", [404, 409])
def test_finish_rejection_is_not_hidden_by_completion_or_cancellation(plan, stub, tmp_path, source_ref, notebook, status):
  from ifed.errors import DriverError
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(poll=0.01).result(timeout=5)
  stub.finish_status = status
  stub.finish_response = {"error": "another client started an iteration"}
  with pytest.raises(DriverError) as raised:
    handle.close()
  assert raised.value.status == status
  assert stub.cancel_calls == []
  assert "Session completion failed" in notebook.calls[-1][1]
  assert ">Completed</span>" not in notebook.calls[-1][1]


def test_normal_session_exit_surfaces_finish_failure(plan, stub, tmp_path, source_ref):
  from ifed.errors import DriverError
  stub.finish_status = 409
  stub.finish_response = {"error": "another client started an iteration"}
  with pytest.raises(DriverError):
    with _session_handle(plan, stub, tmp_path, source_ref) as handle:
      handle.step(poll=0.01).result(timeout=5)
  assert stub.cancel_calls == []


def test_failed_session_cleanup_preserves_the_context_exception(plan, stub, tmp_path, source_ref, monkeypatch):
  from ifed.errors import DriverError
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  def fail_cancel(*args):
    raise DriverError("driver unavailable")
  monkeypatch.setattr(handle._driver, "cancel", fail_cancel)
  with pytest.warns(UserWarning, match="could not close session"), pytest.raises(RuntimeError, match="client failed"):
    with handle:
      handle.step(poll=0.01).result(timeout=5)
      raise RuntimeError("client failed")
  assert stub.finish_calls == []


def test_unconfirmed_finish_does_not_show_success(plan, stub, tmp_path, source_ref, notebook, monkeypatch):
  from ifed.remote import _task
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  handle.step(poll=0.01).result(timeout=5)
  deadline = _task.Deadline
  monkeypatch.setattr(_task, "Deadline", lambda timeout: deadline(0))
  with pytest.raises(TimeoutError, match="confirm completion"):
    handle.close()
  assert "Session completion unconfirmed" in notebook.calls[-1][1]
  assert ">Completed</span>" not in notebook.calls[-1][1]
  assert stub.cancel_calls == []


def test_session_terminal_leaves_one_summary_and_preserves_metric_prints(
  plan, stub, tmp_path, source_ref, terminal, monkeypatch, capsys
):
  from rich.live import Live
  from ifed import _progress
  summaries = []
  stop = Live.stop
  def record_stop(live):
    summaries.append(live.transient)
    stop(live)
  monkeypatch.setattr(Live, "stop", record_stop)
  with _session_handle(plan, stub, tmp_path, source_ref) as handle:
    for number in (1, 2):
      handle.step(poll=0.01).result(timeout=5)
      print(f"iteration {number}: metrics")
  assert capsys.readouterr().out == "iteration 1: metrics\niteration 2: metrics\n"
  assert summaries == [True, True, False]
  assert _progress._LIVE_OWNER is None
  assert handle._progress._last.message == "Completed"
  assert handle._progress._last.iteration == 2
  assert not handle._progress._last.total
  assert handle._progress._last.percentage is None
  assert "Cancellation requested" not in terminal.getvalue()


@pytest.mark.parametrize("value", [None, 0, 1, "false"])
def test_session_rejects_invalid_cancel_on_exit_before_requests(plan, stub, value):
  with pytest.raises(TypeError, match="cancel_on_exit"):
    session(
      Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
           aggregate=plan.aggregate, finalize=plan.finalize),
      FederatedDatastore(server=stub.endpoint), cancel_on_exit=value,
    )
  assert stub.requests == []


def test_remote_background_step_does_not_keep_python_alive():
  import subprocess

  script = """
import time
from threading import Event
from ifed.remote import Session

started = Event()
def work(*args):
  started.set()
  time.sleep(60)
handle = Session(task_id="background", driver=None, work_dir="unused", prepare=None,
                 source={"path": "init.pt", "checksum": "0" * 64}, initial_state=None, keep=True, cancel_on_exit=False)
handle._step = work
handle.step()
assert started.wait(5)
handle.close()
"""
  completed = subprocess.run([sys.executable, "-c", script], capture_output=True, text=True, timeout=15)
  assert completed.returncode == 0, completed.stderr


def test_future_cancel_waits_for_confirmation_and_notifies_waiters(
  plan, stub, tmp_path, source_ref, monkeypatch
):
  stub.iteration_records[1] = {"iterationNumber": 1}
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  requested, confirm = threading.Event(), threading.Event()
  original = handle._cancel

  def deferred(number):
    requested.set()
    return original(number) if confirm.is_set() else {}

  monkeypatch.setattr(handle, "_cancel", deferred)
  with handle, ThreadPoolExecutor(max_workers=4) as pool:
    future = handle.step(poll=60)
    callbacks = []
    future.add_done_callback(lambda done: callbacks.append((done.cancelled(), done.cancel())))
    waiting = pool.submit(wait, [future], timeout=5)
    completed = pool.submit(lambda: list(as_completed([future], timeout=5)))
    cancelling = pool.submit(future.cancel)
    try:
      assert requested.wait(5)
      concurrent_cancel = pool.submit(future.cancel)
      with pytest.raises(TimeoutError):
        cancelling.result(timeout=0.05)
      assert future.running()
      assert not future.done()
      assert not future.cancelled()
    finally:
      confirm.set()
    assert cancelling.result(timeout=5)
    assert concurrent_cancel.result(timeout=5)
    assert waiting.result(timeout=5).done == {future}
    assert completed.result(timeout=5) == [future]
    assert callbacks == [(True, True)]
    with pytest.raises(CancelledError):
      future.exception()
    with pytest.raises(CancelledError):
      handle.result()


@pytest.mark.parametrize("old_cancelled", [False, True])
def test_cancelling_old_future_does_not_cancel_current_round(
  plan, stub, tmp_path, source_ref, old_cancelled
):
  with _session_handle(plan, stub, tmp_path, source_ref) as handle:
    if old_cancelled:
      stub.iteration_records[1] = {"iterationNumber": 1}
    old = handle.step(poll=0.01)
    if old_cancelled:
      assert old.cancel()
    else:
      old.result(timeout=5)
    stub.iteration_records[2] = {"iterationNumber": 2}
    current = handle.step(poll=0.01)
    assert old.cancel() is old_cancelled
    with pytest.raises(TimeoutError):
      current.result(timeout=0.05)
    assert stub.iteration_cancels == ([1] if old_cancelled else [])
    stub.iteration_records[2] = stub.succeeded(2, source_ref)
    assert current.result(timeout=5) == plan.ServerState(params=None)
    assert not current.cancel()


def test_cancel_before_iteration_acceptance_waits_for_its_own_round(
  plan, stub, tmp_path, source_ref, monkeypatch
):
  stub.iteration_records[1] = {"iterationNumber": 1}
  handle = _session_handle(plan, stub, tmp_path, source_ref)
  requested, accept = threading.Event(), threading.Event()
  original = handle._driver.create_iteration

  def delayed(*args):
    requested.set()
    assert accept.wait(5)
    return original(*args)

  monkeypatch.setattr(handle._driver, "create_iteration", delayed)
  with handle, ThreadPoolExecutor(max_workers=1) as pool:
    future = handle.step(poll=0.01)
    assert requested.wait(5)
    cancelling = pool.submit(future.cancel)
    try:
      with pytest.raises(TimeoutError):
        cancelling.result(timeout=0.05)
      assert not future.cancelled()
      assert stub.iteration_cancels == []
    finally:
      accept.set()
    assert cancelling.result(timeout=5)
    assert stub.iteration_cancels == [1]
    assert handle.iteration == 1


@pytest.mark.parametrize("network_failure", [False, True])
def test_cancel_does_not_misreport_another_failure_as_cancellation(
  plan, stub, tmp_path, source_ref, monkeypatch, network_failure
):
  from ifed.errors import DriverError

  stub.iteration_records[1] = {"iterationNumber": 1}
  handle = _session_handle(plan, stub, tmp_path, source_ref)

  def failed(number):
    if network_failure:
      raise DriverError("cancel request failed", status=500)
    return {"iterationNumber": number, "error": "agent failed"}

  monkeypatch.setattr(handle, "_cancel", failed)
  with handle:
    future = handle.step(poll=0.01)
    assert not future.cancel()
    assert future.done()
    assert not future.cancelled()
    with pytest.raises(DriverError if network_failure else TaskFailed):
      future.result()


@pytest.fixture
def attachable(plan, stub):
  task = _submit(plan, stub, cancel_on_exit=False)
  spec = stub.create_bodies[-1]["computation"]
  source = spec["sourceState"]
  stub.attachment_response = {
    "taskId": task.task_id, "engine": spec["engine"], "iterationCount": 0,
    "storage": {"type": "Http", "endpoint": stub.endpoint},
    "currentStatePath": source["path"], "currentState": source,
    "requestedIteration": 0, "completedIteration": 0, "iteration": None,
  }
  task.close()
  return stub.attachment_response


def _attach(plan, stub, snapshot, *, opener=None, **kwargs):
  local_plan = Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
                    aggregate=plan.aggregate, finalize=plan.finalize)
  opener = opener or (session if snapshot["iterationCount"] == 0 else submit)
  return opener(local_plan, FederatedDatastore(server=stub.endpoint),
                attach_to=snapshot["taskId"], **{"cancel_on_exit": False, **kwargs})


def test_attach_restores_initial_state_using_local_plan_without_compilation(plan, stub, attachable, monkeypatch):
  def forbidden(*args, **kwargs):
    pytest.fail("attachment must not compile or call init")

  monkeypatch.setattr(_client, "_compile", forbidden)
  monkeypatch.setattr(plan, "init", forbidden)
  creates = len(stub.create_bodies)
  previous = len(stub.requests)
  with _attach(plan, stub, attachable) as handle:
    assert isinstance(handle, Session)
    assert handle.iteration == 0
    assert type(handle.result()) is plan.ServerState
    assert handle.result() == plan.ServerState(params=None)
    assert stub.iteration_specs == []
    assert handle.step(poll=0.01).result(timeout=5) == plan.ServerState(params=None)
    assert stub.iteration_specs[-1]["sourceState"] == attachable["currentState"]
  assert len(stub.create_bodies) == creates
  assert not any(request["method"] == "GET" and "server_plan" in request["path"]
                 for request in stub.requests[previous:])
  assert stub.cancel_calls == []
  assert not os.path.exists(handle.work_dir)


@pytest.mark.parametrize("outcome", ["success", "failure", "cancelled", "running"])
def test_attach_recovers_latest_iteration_without_repeating_it(plan, stub, attachable, outcome, notebook):
  source = attachable["currentState"]
  record = {"iterationNumber": 2, "storage": attachable["storage"], "sourceChecksum": source["checksum"]}
  if outcome == "success":
    record = stub.succeeded(2, source)
  elif outcome in ("failure", "cancelled"):
    record["error"] = "cancelled by client" if outcome == "cancelled" else "agents gone"
  attachable.update(requestedIteration=2, completedIteration=1 if outcome == "running" else 2,
                    iteration=record)
  stub.iteration_records[2] = record
  with _attach(plan, stub, attachable) as handle:
    assert handle.iteration == 2
    if outcome == "running":
      with pytest.raises(ValueError, match="already has an iteration"):
        handle.step()
      with ThreadPoolExecutor(max_workers=1) as pool:
        waiting = pool.submit(handle.result)
        with pytest.raises(TimeoutError):
          waiting.result(timeout=0.05)
        assert stub.iteration_specs == []
        stub.iteration_records[2] = stub.succeeded(2, source)
        assert waiting.result(timeout=5) == plan.ServerState(params=None)
    elif outcome == "success":
      assert handle.result() == plan.ServerState(params=None)
    else:
      with pytest.raises(CancelledError if outcome == "cancelled" else TaskFailed):
        handle.result()
    assert stub.iteration_specs == []
    handle.step(poll=0.01).result(timeout=5)
    assert [call[2] for call in notebook.calls if call[0] == "display"] == [threading.get_ident()]
    assert stub.iteration_specs[-1]["afterIteration"] == 2
    assert stub.iteration_specs[-1]["sourceState"] == source


def test_attached_session_keeps_canonical_refs_when_downloads_are_signed(plan, stub, attachable):
  source = attachable["currentState"]
  signed = {**source, "path": "/" + source["path"] + "?signature=download"}
  attachable["currentState"] = signed
  stub.iteration_records[1] = {**stub.succeeded(1, source), "targetState": signed,
                               "targetReference": source}
  with _attach(plan, stub, attachable) as handle:
    handle.step(poll=0.01).result(timeout=5)
    handle.step(poll=0.01).result(timeout=5)
  assert [spec["sourceState"] for spec in stub.iteration_specs] == [source, source]


@pytest.mark.parametrize("finished", [False, True])
def test_attach_managed_task_waits_and_decodes_original_result(plan, stub, attachable, finished):
  attachable["iterationCount"] = 3
  result = {"storage": attachable["storage"], "targetState": attachable["currentState"]}
  if not finished:
    stub.status_queue.append({"taskId": attachable["taskId"], "result": None})
  stub.status_queue.append({"taskId": attachable["taskId"], "result": result})
  with _attach(plan, stub, attachable) as handle:
    assert isinstance(handle, Task) and not isinstance(handle, Session)
    handle.wait(poll=0.01)
    assert handle.result() == plan.ServerState(params=None)
  assert stub.cancel_calls == []
  assert stub.iteration_specs == []


def test_attachment_rejects_unrecoverable_session_without_running_init(plan, stub, attachable):
  attachable.update(currentStatePath=None, currentState=None)
  with pytest.raises(ValueError, match="no saved initial"):
    _attach(plan, stub, attachable)
  assert stub.iteration_specs == []
  assert stub.cancel_calls == []


def test_attachment_download_checks_checksum(plan, stub, attachable):
  attachable["currentState"]["checksum"] = "wrong"
  with pytest.raises(Exception, match="Checksum mismatch"):
    _attach(plan, stub, attachable)
  assert stub.cancel_calls == []


def test_attachment_cancels_on_exit_by_default(plan, stub, attachable):
  local_plan = Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
                    aggregate=plan.aggregate, finalize=plan.finalize)
  with session(local_plan, FederatedDatastore(server=stub.endpoint), attach_to=attachable["taskId"]):
    pass
  assert stub.cancel_calls == [(attachable["taskId"], {"force": False})]


def test_attach_completed_session_downloads_state_once(plan, stub, attachable):
  source = attachable["currentState"]
  attachable.update(requestedIteration=1, completedIteration=1, iteration=stub.succeeded(1, source))
  with _attach(plan, stub, attachable) as handle:
    assert handle.result() == plan.ServerState(params=None)
  reads = [request for request in stub.requests
           if request["method"] == "GET" and request["path"].split("?")[0].lstrip("/") == source["path"]]
  assert len(reads) == 1


@pytest.mark.parametrize("opener, count, expected", [(session, 3, "submit"), (submit, 0, "session")])
def test_attachment_rejects_wrong_task_mode(plan, stub, attachable, opener, count, expected):
  attachable["iterationCount"] = count
  with pytest.raises(ValueError, match=expected):
    _attach(plan, stub, attachable, opener=opener)
  assert stub.iteration_specs == []
  assert stub.cancel_calls == []


@pytest.mark.parametrize("opener", [session, submit])
@pytest.mark.parametrize("task_id", ["", " ", 42])
def test_attachment_rejects_invalid_task_id(plan, stub, opener, task_id):
  local_plan = Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
                    aggregate=plan.aggregate, finalize=plan.finalize)
  with pytest.raises(ValueError, match="attach_to must be a nonempty"):
    opener(local_plan, FederatedDatastore(server=stub.endpoint), attach_to=task_id)
  assert stub.requests == []


@pytest.mark.parametrize("opener", [session, submit])
def test_attachment_rejects_local_datastore(plan, opener):
  local_plan = Plan(model=plan.TinyModel, init=plan.init, prepare=plan.prepare,
                    aggregate=plan.aggregate, finalize=plan.finalize)
  with pytest.raises(ValueError, match="requires a FederatedDatastore"):
    opener(local_plan, LocalDatastore(datasets=[]), attach_to="existing-task")


def test_attachment_ignores_creation_settings(plan, stub, attachable):
  attachable["iterationCount"] = 3
  previous = len(stub.requests)
  with _attach(plan, stub, attachable, iterations=0, metrics="unused", device="cuda"):
    pass
  assert all(request["method"] == "GET" for request in stub.requests[previous:])


def test_submission_display_failure_keeps_created_task(plan, stub, notebook, caplog):
  notebook.failure = BrokenPipeError("display disconnected")
  with _submit(plan, stub, cancel_on_exit=False) as task:
    assert task.task_id == stub.create_response["taskId"]
  assert len(stub.create_bodies) == 1
  assert caplog.text.count("Progress display disabled") == 1


def test_session_reuses_notebook_display_from_calling_thread(plan, stub, tmp_path, source_ref, notebook):
  handle = _session_handle(plan, stub, tmp_path, source_ref, cancel_on_exit=False)
  for _ in range(2):
    assert handle.step(poll=0.01).result(timeout=5) == plan.ServerState(params=None)
  assert [call[2] for call in notebook.calls if call[0] == "display"] == [threading.get_ident()]
  assert any(call[2] != threading.get_ident() for call in notebook.calls if call[0] == "update")
  assert "Iteration 2" in notebook.calls[-1][1]
  assert ">Completed</span>" in notebook.calls[-1][1]
  assert len(stub.iteration_specs) == 2


def test_session_display_failure_does_not_change_future_outcome(plan, stub, tmp_path, source_ref, notebook):
  handle = _session_handle(plan, stub, tmp_path, source_ref, cancel_on_exit=False)
  notebook.failure = RuntimeError("notebook disconnected")
  assert handle.step(poll=0.01).result(timeout=5) == plan.ServerState(params=None)
  stub.iteration_records[2] = {"iterationNumber": 2, "error": "agents gone"}
  with pytest.raises(TaskFailed, match="agents gone"):
    handle.step(poll=0.01).result(timeout=5)


def test_wait_timeout_is_not_reported_as_completion(stub, tmp_path, capsys):
  task = Task(task_id="waiting", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True, progress=True)
  with pytest.raises(TimeoutError):
    task.wait(timeout=0)
  out, err = capsys.readouterr()
  assert out == ""
  assert "Stopped waiting; task may still be running" in err
  assert "completed" not in err.lower()
  assert stub.status_calls == 0
  assert stub.cancel_calls == []


def test_cancel_does_not_label_an_already_completed_task_as_cancelled(stub, tmp_path, capsys):
  stub.cancel_response = {"taskId": "complete", "result": {"targetState": {}}, "cancelled": False}
  task = Task(task_id="complete", driver=Driver(stub.endpoint), work_dir=str(tmp_path),
              prepare=_dummy_prepare, keep=True, progress=True)
  task.cancel()
  out, err = capsys.readouterr()
  assert "Computation completed" in err
  assert "Cancellation requested" not in err
  assert out == ""


def test_result_keeps_terminal_display_through_wait_and_download(tmp_path, terminal, monkeypatch):
  from types import SimpleNamespace
  from rich.live import Live
  from ifed import _progress

  statuses = iter([{}, {"result": {"targetState": {}}}, {"result": {"targetState": {}}}])
  driver = SimpleNamespace(status=lambda *args, **kwargs: next(statuses))
  task = Task(task_id="terminal", driver=driver, work_dir=str(tmp_path), prepare=_dummy_prepare, keep=True)
  owners = []
  def decode(result):
    owners.append(_progress._LIVE_OWNER)
    return "decoded"
  monkeypatch.setattr(task, "_decode", decode)
  stopped = []
  original = Live.stop
  def stop(live):
    stopped.append(live)
    original(live)
  monkeypatch.setattr(Live, "stop", stop)
  with task._progress.operation(handoff=True):
    task._progress.update("Submitted")
  submission_owner = _progress._LIVE_OWNER
  assert task.result() == "decoded"
  assert len(stopped) == 1
  assert owners[0] is submission_owner
  assert _progress._LIVE_OWNER is None
  assert task.result() == "decoded"
  assert len(stopped) == 1


@pytest.mark.parametrize("total", [0, 10])
def test_overall_progress_uses_server_percentage_only_for_managed_tasks(tmp_path, notebook, total):
  task = Task(task_id="progress", driver=None, work_dir=str(tmp_path), prepare=_dummy_prepare, keep=True)
  task._show_status({"progress": {
    "currentIteration": 6, "totalIterations": total, "phase": "AGGREGATE", "percentage": 58,
  }})
  assert ('aria-valuemax="100" aria-valuenow="58"' in notebook.calls[-1][1]) is (total > 0)
  assert ("58%" in notebook.calls[-1][1]) is (total > 0)


@pytest.mark.parametrize("outcome", [None, "result", "error", "cancelled"])
def test_remote_progress_selects_iteration_warnings_or_task_totals(tmp_path, notebook, outcome):
  task = Task(task_id="progress", driver=None, work_dir=str(tmp_path), prepare=_dummy_prepare, keep=True)
  status = {"progress": {"currentIteration": 2, "totalIterations": 3, "phase": "FEDERATE"},
            "errors": {"countsByCategory": {"NETWORK": 3, "ENGINE_CRASH": 1}, "perIteration": [
              {"iteration": 1, "countsByCategory": {"NETWORK": 3}},
              {"iteration": 2, "countsByCategory": {"ENGINE_CRASH": 1}}]}}
  if outcome:
    status[outcome] = True
  task._show_status(status)
  rendered = notebook.calls[-1][1]
  assert 'ENGINE_CRASH: 1' in rendered
  assert ('NETWORK: 3' in rendered) is (outcome is not None)
  if not outcome:
    assert '>Failed</span>' not in rendered
    status['progress']['currentIteration'] = 3
    task._show_status(status)
    assert '<details' not in notebook.calls[-1][1]


def test_session_progress_uses_requested_iteration_warnings(tmp_path, notebook):
  task = Task(task_id="progress", driver=None, work_dir=str(tmp_path), prepare=_dummy_prepare, keep=True)
  task._show_status({"progress": {"currentIteration": 2, "phase": "FEDERATE"},
                     "errors": {"perIteration": [
                       {"iteration": 1, "countsByCategory": {"NETWORK": 1}},
                       {"iteration": 2, "countsByCategory": {"ENGINE_CRASH": 2}}]}}, iteration=1)
  assert 'NETWORK: 1' in notebook.calls[-1][1]
  assert 'ENGINE_CRASH' not in notebook.calls[-1][1]


def test_remote_progress_keeps_actual_warnings_separate_from_errors(tmp_path, notebook):
  task = Task(task_id="progress", driver=None, work_dir=str(tmp_path), prepare=_dummy_prepare, keep=True)
  report = {"warning": {"reason": "MPS_PRECISION_REDUCED", "stage": "TRAINING",
                        "field": {"kind": "SOURCE_OUTPUT", "name": "x", "dataset": None}}, "count": 2}
  status = {"progress": {"currentIteration": 1, "phase": "FEDERATE"},
            "errors": {"perIteration": [{"iteration": 1, "countsByCategory": {"NETWORK": 1},
                                         "warnings": [report]}]}}
  task._show_status(status)
  rendered = notebook.calls[-1][1]
  assert '<summary><strong>Errors</strong> (1)</summary>' in rendered
  assert '<summary><strong>Warnings</strong> (2)</summary>' in rendered
  assert "float64 was converted to float32" in rendered
  assert "CUDA" in rendered
  status.update(result=True, warnings=[report])
  task._show_status(status)
  assert '<summary><strong>Warnings</strong> (2)</summary>' in notebook.calls[-1][1]
