"""Client protocol test against a stub driver.

The stub implements the driver + Http artifact-storage endpoints and runs each
submitted batch task with the real phase runner (`ifed_server.run_phase` in
pickled-plan mode) over pre-baked agent results — everything except the Kotlin
services and native agent training (the simulation E2E, which needs the tool
JAR + native bridge, covers those).
"""

import hashlib
import json
import tempfile
import threading
import zipfile
from dataclasses import FrozenInstanceError
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Dict

import pytest
import torch

import ifed
from ifed import (
  AssignSeparationPolicy,
  Client,
  ComputationPolicy,
  ConfigurationError,
  DataAvailability,
  DriverError,
  Float,
  IdleDeadlineExceededError,
  ModelState,
  Population,
  Requirements,
  RoundInProgressError,
  RoundResultExpiredError,
  Task,
  pytorch,
)
from ifed._bundle import _pyproject_source, data_availability_from_config
from ifed_server import run_phase
from ifed_server.phases import _save_agent_state_blob


class Points(ifed.Dataset):
  x = Float()
  y = Float()


def loss_fn(params: Dict[str, torch.Tensor], data: Dict[str, torch.Tensor]) -> torch.Tensor:
  pred = data["x"].unsqueeze(1) @ params["w"] + params["b"]
  return ((pred.squeeze(-1) - data["y"]) ** 2).mean()


def _functional_model():
  return ifed.FunctionalModel(
    loss=loss_fn,
    params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
    data=Points,
    batch_size=4,
  )


class _StubDriver:
  """Runs each task cycle: init|sourceState -> prepare -> two fake agent
  gradient states -> aggregate -> finalize; exposes the released state.
  Batch tasks run on create; interactive tasks run one cycle per round input.
  Task ids are client-generated (spec["taskId"]); create is idempotent by id."""

  def __init__(self):
    self.root = Path(tempfile.mkdtemp(prefix="stub-driver-"))
    self.blobs = {}
    self.tasks = {}          # task_id -> spec
    self.results = {}        # task_id -> (path, checksum)
    self.round_inputs = {}   # task_id -> [round body, ...]
    self.round_results = {}  # task_id -> {iteration: (path, checksum)}
    self.completed = set()
    self.cancelled = set()
    self.errors = {}         # task_id -> message (skips execution; surfaced in status)
    self.expired = set()     # (task_id, iteration) -> round result 410s
    self.idle_expired = set()  # task ids whose next round submission is rejected after idle expiry
    self.upload_requests = []
    self.init_calls = 0
    self._next = 0

  def create_task(self, spec) -> str:
    task_id = spec.get("taskId")
    if not task_id:
      self._next += 1
      task_id = f"task-{self._next}"
    if task_id in self.tasks:
      return task_id  # idempotent create
    self.tasks[task_id] = spec
    self.round_inputs[task_id] = []
    self.round_results[task_id] = {}
    if not spec.get("interactive"):
      raw = self._run_cycle(task_id, source=(spec["computation"].get("sourceState") or {}).get("path"))
      result_path = f"results/{task_id}.state"
      self.blobs[result_path] = raw
      self.results[task_id] = (result_path, hashlib.sha256(raw).hexdigest())
    return task_id

  def submit_round(self, task_id, body) -> None:
    self.round_inputs[task_id].append(body)
    if task_id in self.errors:
      return  # the task is "failed": never produce a result
    raw = self._run_cycle(task_id, source=None if body["useInit"] else body["path"])
    path = f"results/{task_id}-round-{body['iteration']}.state"
    self.blobs[path] = raw
    self.round_results[task_id][body["iteration"]] = (path, hashlib.sha256(raw).hexdigest())

  def _plan_dir(self, task_id) -> Path:
    plan_dir = self.root / f"{task_id}-plan"
    if not plan_dir.exists():
      plan_zip = self.root / f"{task_id}-plan.zip"
      plan_zip.write_bytes(self.blobs[self.tasks[task_id]["computation"]["serverPlan"]["path"]])
      with zipfile.ZipFile(plan_zip) as zf:
        zf.extract("callbacks.pkl", plan_dir)
    return plan_dir

  def _run_cycle(self, task_id, source) -> bytes:
    """One prepare -> federate(faked) -> aggregate -> finalize cycle."""
    plan_dir = self._plan_dir(task_id)
    server_state = self.root / f"{task_id}-server.state"
    if source is None:
      self.init_calls += 1
      run_phase("init", str(plan_dir), json.dumps({"server_state_path": str(server_state)}))
    else:
      server_state.write_bytes(self.blobs[source])

    agent_state = self.root / f"{task_id}-agent.state"
    inter_state = self.root / f"{task_id}-inter.state"
    run_phase("prepare", str(plan_dir), json.dumps({
      "server_state_path": str(server_state),
      "agent_state_path": str(agent_state),
      "inter_state_path": str(inter_state),
    }))

    from ifed._defaults import AgentState
    from ifed.metrics import MetricsBundle

    agent_paths = []
    for i in range(2):
      path = self.root / f"{task_id}-agent-result-{i}.state"
      _save_agent_state_blob(
        AgentState(
          params={"w": torch.full((1, 1), float(i + 1)), "b": torch.full((1,), 0.5)},
          metrics=MetricsBundle(scalars={"_": 0.0}, histograms={"_": [0.0]}),
        ),
        str(path),
      )
      agent_paths.append(str(path))

    aggr_state = self.root / f"{task_id}-aggr.state"
    run_phase("aggregate", str(plan_dir), json.dumps({
      "agent_state_paths": agent_paths,
      "aggr_state_path": str(aggr_state),
    }))
    run_phase("finalize", str(plan_dir), json.dumps({
      "aggr_state_path": str(aggr_state),
      "inter_state_path": str(inter_state),
      "server_state_path": str(server_state),
    }))

    return server_state.read_bytes()


def _make_handler(stub):
  class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
      pass

    def _json(self, obj, status=200):
      raw = json.dumps(obj).encode()
      self.send_response(status)
      self.send_header("Content-Type", "application/json")
      self.send_header("Content-Length", str(len(raw)))
      self.end_headers()
      self.wfile.write(raw)

    def _body(self):
      return self.rfile.read(int(self.headers.get("Content-Length", 0)))

    @property
    def _storage(self):
      return {"type": "Http", "endpoint": f"http://127.0.0.1:{self.server.server_port}/blobs"}

    def do_GET(self):
      from urllib.parse import parse_qs, urlparse

      if self.path.startswith("/driver/v1/uploads"):
        targets = parse_qs(urlparse(self.path).query)["target"]
        stub.upload_requests.append(tuple(targets))
        self._json({
          "storage": self._storage,
          "uploads": {t: {"path": f"uploads/{t}", "uploadUri": f"uploads/{t}"} for t in targets},
        })
      elif self.path.startswith("/blobs/"):
        raw = stub.blobs.get(self.path[len("/blobs/"):])
        if raw is None:
          self.send_error(404)
          return
        self.send_response(200)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)
      elif self.path.startswith("/driver/v1/tasks/") and "/rounds/" in self.path:
        parts = self.path.split("/")
        task_id, iteration = parts[4], int(parts[6])
        if (task_id, iteration) in stub.expired:
          self._json({"code": "ROUND_RESULT_EXPIRED", "message": "expired"}, status=410)
          return
        entry = stub.round_results.get(task_id, {}).get(iteration)
        if entry:
          path, checksum = entry
          self._json({
            "iteration": iteration, "ready": True, "storage": self._storage,
            "targetState": {"path": path, "checksum": checksum},
          })
        else:
          self._json({"iteration": iteration, "ready": False, "storage": None, "targetState": None})
      elif self.path.startswith("/driver/v1/tasks/"):
        task_id = self.path.rsplit("/", 1)[1]
        error = stub.errors.get(task_id)
        cancelled = task_id in stub.cancelled
        if task_id in stub.results:
          path, checksum = stub.results[task_id]
          self._json({
            "taskId": task_id, "error": error, "cancelled": cancelled,
            "result": {"storage": self._storage, "targetState": {"path": path, "checksum": checksum}},
          })
        else:
          self._json({
            "taskId": task_id,
            "result": None,
            "error": error,
            "cancelled": cancelled,
            "state": "IDLE_DEADLINE_EXCEEDED" if task_id in stub.idle_expired else None,
          })
      else:
        self.send_error(404)

    def do_PUT(self):
      if not self.path.startswith("/blobs/"):
        self.send_error(404)
        return
      stub.blobs[self.path[len("/blobs/"):]] = self._body()
      self._json({})

    def do_POST(self):
      body = self._body()
      if self.path == "/driver/v1/tasks":
        task_id = stub.create_task(json.loads(body))
        self._json({"taskId": task_id, "result": None, "error": None})
      elif self.path.startswith("/driver/v1/tasks/") and self.path.endswith("/rounds"):
        task_id = self.path.split("/")[4]
        if task_id in stub.idle_expired:
          self._json({"code": "TASK_COMPLETED", "message": "idle deadline exceeded"}, status=409)
          return
        stub.submit_round(task_id, json.loads(body))
        self._json({}, status=202)
      elif self.path.startswith("/driver/v1/tasks/") and self.path.endswith(":complete"):
        task_id = self.path[len("/driver/v1/tasks/"):-len(":complete")]
        stub.completed.add(task_id)
        self._json({"taskId": task_id})
      elif self.path.startswith("/driver/v1/tasks/") and self.path.endswith(":cancel"):
        task_id = self.path[len("/driver/v1/tasks/"):-len(":cancel")]
        stub.cancelled.add(task_id)
        self._json({"taskId": task_id})
      else:
        self.send_error(404)

  return Handler


@pytest.fixture
def stub_driver():
  stub = _StubDriver()
  server = ThreadingHTTPServer(("127.0.0.1", 0), _make_handler(stub))
  thread = threading.Thread(target=server.serve_forever, daemon=True)
  thread.start()
  try:
    yield stub, f"http://127.0.0.1:{server.server_port}"
  finally:
    server.shutdown()
    thread.join()


def test_pytorch_compile_builds_reusable_artifacts(tmp_path):
  model = _functional_model()
  plan = pytorch.compile(model, work_dir=str(tmp_path))

  assert plan.agent_plan == tmp_path / "agent-plan.zip"
  assert plan.server_plan == tmp_path / "server-plan.zip"
  assert plan.agent_plan.exists()
  assert plan.server_plan.exists()
  assert plan.config_json == tmp_path / "build" / "agent" / "config.json"
  assert plan.result_cls.__name__ == "RoundResult"


def test_server_plan_environment_does_not_pin_the_client_sdk():
  assert "ifed-sdk" not in _pyproject_source()


def test_pytorch_compile_restores_callers_working_directory(tmp_path, monkeypatch):
  caller_dir = tmp_path / "caller"
  caller_dir.mkdir()
  monkeypatch.chdir(caller_dir)

  pytorch.compile(_functional_model(), work_dir=str(tmp_path / "compiled"))

  assert Path.cwd() == caller_dir


def test_native_interactive_task_is_inert_until_iterated(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  task = Task(
    plan=plan,
    population=Population(name="/hive", cardinality=2),
    iterations=3,
    interactive=True,
  )

  with Client(server=endpoint) as client:
    run = client.create_task(task)
    assert stub.init_calls == 0
    assert stub.round_inputs[run.task_id] == []

    first = run.iterate()
    assert first.task_id == run.task_id
    assert first.iteration == 1
    out1 = first.result()
    assert stub.init_calls == 1

    with pytest.raises(DriverError, match="first round"):
      run.iterate()

    out2 = run.iterate(ModelState(
      params={"w": torch.ones(1, 1), "b": torch.zeros(1)}
    )).result()

  assert out1.count == out2.count == 2
  assert stub.init_calls == 1
  inputs = stub.round_inputs[run.task_id]
  assert inputs[0]["useInit"] is True
  assert inputs[1]["useInit"] is False and inputs[1]["path"]


def test_client_generates_and_sends_task_id(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  with Client(server=endpoint) as client:
    run = client.create_task(Task(
      plan=plan, population=Population(name="/hive", cardinality=2),
      iterations=2, interactive=True,
    ))
  # The id the driver stored is exactly the client-generated one it returned.
  assert run.task_id.startswith("task-")
  assert run.task_id in stub.tasks
  assert stub.tasks[run.task_id]["taskId"] == run.task_id


def test_iterate_rejects_a_second_outstanding_round(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  with Client(server=endpoint) as client:
    run = client.create_task(Task(
      plan=plan, population=Population(name="/hive", cardinality=2),
      iterations=5, interactive=True,
    ))
    handle = run.iterate()
    # A second iterate() before finalizing the first is rejected.
    with pytest.raises(RoundInProgressError):
      run.iterate(ModelState(params={"w": torch.ones(1, 1), "b": torch.zeros(1)}))
    handle.result()  # finalize -> next iterate is allowed
    run.iterate(ModelState(params={"w": torch.ones(1, 1), "b": torch.zeros(1)})).result()


def test_iterate_normalizes_post_idle_submission_rejection(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  client = Client(endpoint)
  try:
    run = client.create_task(Task(
      plan=plan, population=Population(name="/hive", cardinality=2),
      iterations=None, interactive=True,
    ))
    run.iterate().result()
    stub.idle_expired.add(run.task_id)

    with pytest.raises(IdleDeadlineExceededError, match="idle deadline"):
      run.iterate(ModelState(params={"w": torch.ones(1, 1), "b": torch.zeros(1)}))

    assert run._finished
    assert run.task_id not in client._created_task_ids
  finally:
    client.close()


def test_unbounded_interactive_task_iterates_until_complete(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  with Client(server=endpoint) as client:
    run = client.create_task(Task(
      plan=plan, population=Population(name="/hive", cardinality=2),
      iterations=None, interactive=True,
    ))
    assert run.rounds is None
    for _ in range(4):
      run.iterate(ModelState(params={"w": torch.ones(1, 1), "b": torch.zeros(1)})).result()
    assert len(stub.round_inputs[run.task_id]) == 4
    run.complete()
  assert stub.tasks[run.task_id]["iterationCount"] is None
  assert run.task_id in stub.completed


def test_bounded_interactive_task_completes_after_final_round(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  with Client(server=endpoint) as client:
    run = client.create_task(Task(
      plan=plan, population=Population(name="/hive", cardinality=2),
      iterations=1, interactive=True,
    ))
    run.iterate().result()
    assert run._finished
    assert run.task_id not in client._created_task_ids
  assert run.task_id in stub.completed


def test_complete_is_idempotent(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  with Client(server=endpoint) as client:
    run = client.create_task(Task(
      plan=plan, population=Population(name="/hive", cardinality=2),
      iterations=3, interactive=True,
    ))
    run.complete()
    run.complete()  # no error
  assert run.task_id in stub.completed


def test_close_is_transport_only_and_does_not_settle_tasks(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  client = Client(server=endpoint)
  run = client.create_task(Task(
    plan=plan, population=Population(name="/hive", cardinality=2),
    iterations=3, interactive=True,
  ))
  client.close()
  # close() must not complete or cancel the run.
  assert run.task_id not in stub.completed
  assert run.task_id not in stub.cancelled


def test_expired_round_result_raises(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  with Client(server=endpoint) as client:
    run = client.create_task(Task(
      plan=plan, population=Population(name="/hive", cardinality=2),
      iterations=2, interactive=True,
    ))
    handle = run.iterate()
    stub.expired.add((run.task_id, 1))  # the finalized round result has aged out
    with pytest.raises(RoundResultExpiredError):
      handle.result()


def test_native_task_serializes_policy_and_compiled_data_schema(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  task = Task(
    plan=plan,
    population=Population(name="/native", cardinality=3, version="1.2.*"),
    policy=ComputationPolicy(
      data_availability=(
        DataAvailability(Points, version="2.0.0", min_count=2, slice=4),
      ),
      assign_separation=AssignSeparationPolicy(iteration_delta=3),
      requirements=Requirements(
        cpu_count=2,
        gpu=False,
        os=("macos",),
        runtime_version="3.2.*",
      ),
    ),
    iterations=4,
    interactive=True,
    round_input_timeout=60,
    idle_deadline=120,
  )

  with Client(server=endpoint) as client:
    run = client.create_task(task)

  spec = stub.tasks[run.task_id]
  assert spec["population"] == {
    "name": "/native",
    "cardinality": 3,
    "version": {
      "min": {"major": 1, "minor": 2, "patch": 0},
      "max": {"major": 1, "minor": 2, "patch": 2**31 - 1},
    },
  }
  assert spec["computation"]["policy"] == {
    "dataAvailability": [{
      "dataset": "Points",
      "version": "2.0.0",
      "minCount": 2,
      "fields": {"x": "kotlin.Float", "y": "kotlin.Float"},
      "slice": 4,
    }],
    "assignSeparation": {"iterationDelta": 3},
    "require": {
      "cpuCount": 2,
      "gpu": False,
      "os": ["macos"],
      "runtimeVersion": "3.2.*",
    },
  }
  assert spec["roundInputTimeoutSeconds"] == 60
  assert spec["idleDeadlineSeconds"] == 120


def test_non_interactive_task_uses_omitted_or_explicit_initial_state(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  population = Population(name="/hive", cardinality=2)

  with Client(server=endpoint) as client:
    initialized = client.create_task(Task(plan=plan, population=population, iterations=1))
    explicit = client.create_task(Task(
      plan=plan,
      population=population,
      iterations=1,
      initial_state=ModelState(params={"w": torch.ones(1, 1), "b": torch.zeros(1)}),
    ))
    assert initialized.result().count == explicit.result().count == 2

  assert stub.init_calls == 1
  assert stub.tasks[initialized.task_id]["computation"]["sourceState"] is None
  assert stub.tasks[explicit.task_id]["computation"]["sourceState"] is not None
  assert stub.upload_requests.count(("server-plan.zip", "agent-plan.zip")) == 1


def test_round_handle_can_resume_after_timeout(stub_driver, tmp_path):
  stub, endpoint = stub_driver
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  task = Task(
    plan=plan,
    population=Population(name="/hive", cardinality=2),
    iterations=2,
    interactive=True,
  )

  with Client(server=endpoint) as client:
    run = client.create_task(task)
    stub.errors[run.task_id] = ""
    handle = run.iterate()
    with pytest.raises(Exception, match="not ready"):
      handle.result(timeout=0)

    del stub.errors[run.task_id]
    raw = stub._run_cycle(run.task_id, source=None)
    path = f"results/{run.task_id}-round-1.state"
    stub.blobs[path] = raw
    stub.round_results[run.task_id][1] = (path, hashlib.sha256(raw).hexdigest())
    assert handle.result().count == 2
    assert len(stub.round_inputs[run.task_id]) == 1


def test_task_spec_validates_mode_and_iteration_count(tmp_path):
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  population = Population(name="/hive", cardinality=2)
  with pytest.raises(ValueError, match="iterations"):
    Task(plan=plan, population=population, iterations=0)
  with pytest.raises(ValueError, match="unbounded"):
    Task(plan=plan, population=population, iterations=None, interactive=False)
  with pytest.raises(ValueError, match="initial_state"):
    Task(
      plan=plan,
      population=population,
      interactive=True,
      initial_state=ModelState(params=None),
    )


def test_native_task_values_are_immutable():
  population = Population(name="/hive", cardinality=2)
  policy = ComputationPolicy(data_availability=[DataAvailability("Points", min_count=2)])
  with pytest.raises(FrozenInstanceError):
    population.cardinality = 3
  with pytest.raises(FrozenInstanceError):
    policy.assign_separation = AssignSeparationPolicy(iteration_delta=1)


def test_client_requires_an_endpoint(monkeypatch):
  monkeypatch.delenv("IFED_SERVER", raising=False)
  with pytest.raises(ConfigurationError, match="requires an endpoint"):
    Client()


def test_client_uses_environment_server(monkeypatch, stub_driver, tmp_path):
  stub, endpoint = stub_driver
  monkeypatch.setenv("IFED_SERVER", endpoint)
  plan = pytorch.compile(_functional_model(), work_dir=str(tmp_path))
  with Client() as client:
    assert client.endpoint == endpoint
    execution = client.create_task(Task(plan=plan, population=Population(name="/hive", cardinality=2), iterations=1))
    assert execution.result().count == 2


def test_data_availability_mapping(tmp_path):
  config = {
    "datasets": {
      "Docs": {"fields": [
        {"name": "text", "type": "string"},
        {"name": "embedding", "type": "float32", "shape": [8]},
        {"name": "label", "type": "categorical"},
      ]}
    }
  }
  path = tmp_path / "config.json"
  path.write_text(json.dumps(config))
  policies = data_availability_from_config(str(path), overrides={"Docs": {"minCount": 5}})
  assert policies == [{
    "dataset": "Docs",
    "version": None,
    "minCount": 5,
    "fields": {
      "text": "kotlin.String",
      "embedding": "kotlin.collections.List<kotlin.Float>",
      "label": "kotlin.Long",
    },
    "slice": None,
  }]
