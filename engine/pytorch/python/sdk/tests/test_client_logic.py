"""Client/Run state-machine tests that do not require model compilation.

These exercise the 4.0 lifecycle contract (endpoint-only Client, client-generated
task ids, one-outstanding-round, idempotent completion, transport-only close,
expiry mapping) against a lightweight in-memory driver and a fake plan — no
``pytorch.compile`` (which needs the native bridge, covered by test_client.py in CI).
"""

import json
import socket
import sys
import threading
import tomllib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from types import SimpleNamespace

import pytest
import torch

from ifed import (
  Client,
  ConfigurationError,
  ModelState,
  Population,
  ReporterUnavailableError,
  RoundInProgressError,
  RoundResultExpiredError,
  Task,
)
from ifed._bundle import _pyproject_source, pickle_defaults_by_value
from ifed._defaults import RoundResult
from ifed._reporting import _read_frame, _write_frame, reset_active_reporter_for_tests
from ifed_server import save_state_blob


def test_task_environment_pins_producer_python_minor():
  project = tomllib.loads(_pyproject_source())
  expected = f"=={sys.version_info.major}.{sys.version_info.minor}.*"
  assert project["project"]["requires-python"] == expected


def _fake_plan(tmp_path):
  server_plan = tmp_path / "server-plan.zip"
  server_plan.write_bytes(b"server")
  agent_plan = tmp_path / "agent-plan.zip"
  agent_plan.write_bytes(b"agent")
  config = tmp_path / "config.json"
  config.write_text(json.dumps({"datasets": {}}))
  return SimpleNamespace(
    engine="PYTORCH",
    server_plan=server_plan,
    agent_plan=agent_plan,
    config_json=str(config),
    result_cls=RoundResult,
    work_dir=str(tmp_path),
  )


def _result_blob(tmp_path):
  path = tmp_path / "round-result.state"
  with pickle_defaults_by_value():
    save_state_blob(RoundResult(grads={"w": torch.ones(1, 1)}, count=2), str(path))
  return path.read_bytes()


class _MiniDriver:
  """Records lifecycle calls; produces a canned RoundResult per submitted round."""

  def __init__(self, result_blob):
    self.result_blob = result_blob
    self.blobs = {}
    self.tasks = {}
    self.round_inputs = {}
    self.round_results = {}   # task_id -> {iteration: (path, checksum)}
    self.completed = set()
    self.cancelled = set()
    self.expired = set()      # (task_id, iteration)
    self._n = 0

  def create(self, spec):
    task_id = spec.get("taskId")
    if not task_id:
      self._n += 1
      task_id = f"srv-{self._n}"
    if task_id not in self.tasks:
      self.tasks[task_id] = spec
      self.round_inputs[task_id] = []
      self.round_results[task_id] = {}
    return task_id

  def submit(self, task_id, body):
    self.round_inputs[task_id].append(body)
    import hashlib
    path = f"r/{task_id}/{body['iteration']}"
    self.blobs[path] = self.result_blob
    self.round_results[task_id][body["iteration"]] = (path, hashlib.sha256(self.result_blob).hexdigest())


def _handler(driver):
  class H(BaseHTTPRequestHandler):
    def log_message(self, *a):
      pass

    def _send(self, obj, status=200):
      raw = json.dumps(obj).encode()
      self.send_response(status)
      self.send_header("Content-Length", str(len(raw)))
      self.end_headers()
      self.wfile.write(raw)

    def _read(self):
      return self.rfile.read(int(self.headers.get("Content-Length", 0)))

    @property
    def _storage(self):
      return {"type": "Http", "endpoint": f"http://127.0.0.1:{self.server.server_port}/blobs"}

    def do_GET(self):
      from urllib.parse import parse_qs, urlparse
      if self.path.startswith("/driver/v1/uploads"):
        targets = parse_qs(urlparse(self.path).query)["target"]
        self._send({"storage": self._storage,
                    "uploads": {t: {"path": f"u/{t}", "uploadUri": f"u/{t}"} for t in targets}})
      elif self.path.startswith("/blobs/"):
        raw = driver.blobs.get(self.path[len("/blobs/"):])
        if raw is None:
          self.send_error(404); return
        self.send_response(200); self.send_header("Content-Length", str(len(raw))); self.end_headers()
        self.wfile.write(raw)
      elif "/rounds/" in self.path:
        parts = self.path.split("/")
        task_id, iteration = parts[4], int(parts[6])
        if (task_id, iteration) in driver.expired:
          self._send({"code": "ROUND_RESULT_EXPIRED", "message": "expired"}, status=410); return
        entry = driver.round_results.get(task_id, {}).get(iteration)
        if entry:
          path, checksum = entry
          self._send({"iteration": iteration, "ready": True, "storage": self._storage,
                      "targetState": {"path": path, "checksum": checksum}})
        else:
          self._send({"iteration": iteration, "ready": False, "storage": None, "targetState": None})
      elif self.path.startswith("/driver/v1/tasks/"):
        task_id = self.path.rsplit("/", 1)[1]
        self._send({"taskId": task_id, "result": None, "error": None,
                    "cancelled": task_id in driver.cancelled})
      else:
        self.send_error(404)

    def do_PUT(self):
      if not self.path.startswith("/blobs/"):
        self.send_error(404); return
      driver.blobs[self.path[len("/blobs/"):]] = self._read()
      self._send({})

    def do_POST(self):
      body = self._read()
      if self.path == "/driver/v1/tasks":
        self._send({"taskId": driver.create(json.loads(body))})
      elif self.path.endswith("/rounds"):
        task_id = self.path.split("/")[4]
        driver.submit(task_id, json.loads(body))
        self._send({}, status=202)
      elif self.path.endswith(":complete"):
        driver.completed.add(self.path[len("/driver/v1/tasks/"):-len(":complete")])
        self._send({})
      elif self.path.endswith(":cancel"):
        driver.cancelled.add(self.path[len("/driver/v1/tasks/"):-len(":cancel")])
        self._send({})
      else:
        self.send_error(404)

  return H


@pytest.fixture
def driver(tmp_path):
  d = _MiniDriver(_result_blob(tmp_path))
  server = ThreadingHTTPServer(("127.0.0.1", 0), _handler(d))
  thread = threading.Thread(target=server.serve_forever, daemon=True)
  thread.start()
  try:
    yield d, f"http://127.0.0.1:{server.server_port}"
  finally:
    server.shutdown()
    thread.join()


def _interactive_task(tmp_path, iterations=3):
  return Task(
    plan=_fake_plan(tmp_path),
    population=Population(name="/hive", cardinality=2),
    iterations=iterations,
    interactive=True,
  )


def test_client_requires_an_endpoint(monkeypatch):
  monkeypatch.delenv("IFED_SERVER", raising=False)
  with pytest.raises(ConfigurationError, match="requires an endpoint"):
    Client()


def test_client_uses_environment_server(monkeypatch, driver):
  _, endpoint = driver
  monkeypatch.setenv("IFED_SERVER", endpoint)
  with Client() as client:
    assert client.endpoint == endpoint


def test_client_generates_and_sends_task_id(driver, tmp_path):
  d, endpoint = driver
  with Client(server=endpoint) as client:
    run = client.create_task(_interactive_task(tmp_path))
  assert run.task_id.startswith("task-")
  assert d.tasks[run.task_id]["taskId"] == run.task_id


def test_iterate_rejects_a_second_outstanding_round(driver, tmp_path):
  d, endpoint = driver
  with Client(server=endpoint) as client:
    run = client.create_task(_interactive_task(tmp_path, iterations=5))
    handle = run.iterate(ModelState(params={"w": torch.ones(1, 1)}))
    with pytest.raises(RoundInProgressError):
      run.iterate(ModelState(params={"w": torch.ones(1, 1)}))
    handle.result()  # finalize -> next iterate allowed
    run.iterate(ModelState(params={"w": torch.ones(1, 1)})).result()
    assert len(d.round_inputs[run.task_id]) == 2


def test_unbounded_interactive_task_iterates_until_complete(driver, tmp_path):
  d, endpoint = driver
  task = Task(plan=_fake_plan(tmp_path), population=Population(name="/hive", cardinality=2),
             iterations=None, interactive=True)
  with Client(server=endpoint) as client:
    run = client.create_task(task)
    assert run.rounds is None
    for _ in range(4):
      run.iterate(ModelState(params={"w": torch.ones(1, 1)})).result()
    run.complete()
  assert d.tasks[run.task_id]["iterationCount"] is None
  assert len(d.round_inputs[run.task_id]) == 4
  assert run.task_id in d.completed


def test_complete_is_idempotent(driver, tmp_path):
  d, endpoint = driver
  with Client(server=endpoint) as client:
    run = client.create_task(_interactive_task(tmp_path))
    run.complete()
    run.complete()
  assert run.task_id in d.completed


def test_close_is_transport_only_and_does_not_settle_tasks(driver, tmp_path):
  d, endpoint = driver
  client = Client(server=endpoint)
  run = client.create_task(_interactive_task(tmp_path))
  client.close()
  assert run.task_id not in d.completed
  assert run.task_id not in d.cancelled


def test_expired_round_result_raises(driver, tmp_path):
  d, endpoint = driver
  with Client(server=endpoint) as client:
    run = client.create_task(_interactive_task(tmp_path, iterations=2))
    handle = run.iterate(ModelState(params={"w": torch.ones(1, 1)}))
    d.expired.add((run.task_id, 1))
    with pytest.raises(RoundResultExpiredError):
      handle.result()


def test_task_iterations_validation(tmp_path):
  plan = _fake_plan(tmp_path)
  population = Population(name="/hive", cardinality=2)
  with pytest.raises(ValueError, match="iterations"):
    Task(plan=plan, population=population, iterations=0)
  with pytest.raises(ValueError, match="unbounded"):
    Task(plan=plan, population=population, iterations=None, interactive=False)
  with pytest.raises(ValueError, match="idle_deadline"):
    Task(plan=plan, population=population, interactive=True, idle_deadline=0)


# ---- reporting integration under `ifed run` ----

class _Runner:
  """A fake `ifed run` reporting endpoint that acks (or nacks the intent)."""

  def __init__(self, *, nack_intent_reason=None):
    self.nack_intent_reason = nack_intent_reason
    self.events = []
    self._srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    self._srv.bind(("127.0.0.1", 0))
    self._srv.listen(1)
    self.port = self._srv.getsockname()[1]
    threading.Thread(target=self._serve, daemon=True).start()

  def _serve(self):
    try:
      conn, _ = self._srv.accept()
    except OSError:
      return
    with conn:
      try:
        _read_frame(conn)  # hello
        _write_frame(conn, {"type": "hello-ack", "version": [1, 0]})
        while True:
          frame = _read_frame(conn)
          self.events.append(frame)
          if frame["type"] == "task-create-intent" and self.nack_intent_reason:
            _write_frame(conn, {"type": "nack", "eventId": frame["eventId"], "reason": self.nack_intent_reason})
          else:
            _write_frame(conn, {"type": "ack", "eventId": frame["eventId"]})
      except Exception:
        return

  def types(self):
    return [e["type"] for e in self.events]

  def close(self):
    try:
      self._srv.close()
    except OSError:
      pass


@pytest.fixture
def _reset_reporter():
  reset_active_reporter_for_tests()
  yield
  reset_active_reporter_for_tests()


def test_create_task_emits_intent_and_created_under_runner(driver, tmp_path, monkeypatch, _reset_reporter):
  d, endpoint = driver
  runner = _Runner()
  monkeypatch.setenv("IFED_RUN_REPORT", f"127.0.0.1:{runner.port}")
  monkeypatch.setenv("IFED_RUN_TOKEN", "tok")
  try:
    with Client(server=endpoint) as client:
      run = client.create_task(_interactive_task(tmp_path))
    assert runner.types()[:2] == ["task-create-intent", "task-created"]
    # The intent carried this client's normalized endpoint and our task id.
    intent = runner.events[0]
    assert intent["taskId"] == run.task_id
    assert intent["endpoint"].startswith("http://127.0.0.1")
  finally:
    runner.close()


def test_endpoint_mismatch_nack_raises_configuration_error(driver, tmp_path, monkeypatch, _reset_reporter):
  d, endpoint = driver
  runner = _Runner(nack_intent_reason="endpoint-mismatch")
  monkeypatch.setenv("IFED_RUN_REPORT", f"127.0.0.1:{runner.port}")
  monkeypatch.setenv("IFED_RUN_TOKEN", "tok")
  try:
    with Client(server=endpoint) as client:
      with pytest.raises(ConfigurationError, match="conflicts"):
        client.create_task(_interactive_task(tmp_path))
    # The task was never created on the driver.
    assert d.tasks == {}
  finally:
    runner.close()
