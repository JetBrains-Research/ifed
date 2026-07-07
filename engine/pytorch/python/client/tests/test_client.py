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
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Dict

import pytest
import torch

import ifed
from ifed import Float
from ifed_client import Client, RoundInput
from ifed_client._bundle import data_availability_from_config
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
    loss_fn,
    params={"w": torch.zeros(1, 1), "b": torch.zeros(1)},
    data=Points,
    batch_size=4,
  )


class _StubDriver:
  """Runs each batch task: init|sourceState -> prepare -> two fake agent
  gradient states -> aggregate -> finalize; exposes the released state."""

  def __init__(self):
    self.root = Path(tempfile.mkdtemp(prefix="stub-driver-"))
    self.blobs = {}
    self.tasks = {}          # task_id -> spec
    self.results = {}        # task_id -> (path, checksum)
    self._next = 0

  def create_task(self, spec) -> str:
    self._next += 1
    task_id = f"task-{self._next}"
    self.tasks[task_id] = spec
    self._execute(task_id, spec)
    return task_id

  def _execute(self, task_id, spec):
    computation = spec["computation"]
    plan_zip = self.root / f"{task_id}-plan.zip"
    plan_zip.write_bytes(self.blobs[computation["serverPlan"]["path"]])
    plan_dir = self.root / f"{task_id}-plan"
    with zipfile.ZipFile(plan_zip) as zf:
      zf.extract("callbacks.pkl", plan_dir)

    server_state = self.root / f"{task_id}-server.state"
    source = computation.get("sourceState")
    if source is None:
      run_phase("init", str(plan_dir), json.dumps({"server_state_path": str(server_state)}))
    else:
      server_state.write_bytes(self.blobs[source["path"]])

    agent_state = self.root / f"{task_id}-agent.state"
    inter_state = self.root / f"{task_id}-inter.state"
    run_phase("prepare", str(plan_dir), json.dumps({
      "server_state_path": str(server_state),
      "agent_state_path": str(agent_state),
      "inter_state_path": str(inter_state),
    }))

    from ifed_client._defaults import AgentState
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

    raw = server_state.read_bytes()
    result_path = f"results/{task_id}.state"
    self.blobs[result_path] = raw
    self.results[task_id] = (result_path, hashlib.sha256(raw).hexdigest())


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
      elif self.path.startswith("/driver/v1/tasks/"):
        task_id = self.path.rsplit("/", 1)[1]
        if task_id in stub.results:
          path, checksum = stub.results[task_id]
          self._json({
            "taskId": task_id, "error": None, "cancelled": False,
            "result": {"storage": self._storage, "targetState": {"path": path, "checksum": checksum}},
          })
        else:
          self._json({"taskId": task_id, "result": None, "error": None, "cancelled": False})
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


def test_compile_and_submit(stub_driver):
  stub, endpoint = stub_driver
  with Client(server=endpoint) as client:
    plan = client.compile(
      _functional_model(), population="/hive", cardinality=2, poll_interval=0.01
    )
    out1 = plan.submit()                                                    # init path
    out2 = plan.submit(RoundInput(params={"w": torch.ones(1, 1), "b": torch.zeros(1)}))

  # default aggregate: sum of both agents' gradients
  assert torch.equal(out1.grads["w"], torch.full((1, 1), 3.0))
  assert torch.equal(out1.grads["b"], torch.full((1,), 1.0))
  assert out1.count == 2
  assert out2.count == 2

  # two standalone batch tasks were created (one per submit)
  assert len(stub.tasks) == 2
  first, second = stub.tasks["task-1"], stub.tasks["task-2"]
  assert first["interactive"] is False
  assert first["iterationCount"] == 1
  assert first["computation"]["engine"]["type"] == "PYTORCH"
  assert first["computation"]["sourceState"] is None                       # init
  assert second["computation"]["sourceState"] is not None                  # uploaded state
  availability = first["computation"]["policy"]["dataAvailability"]
  assert availability[0]["dataset"] == "Points"
  assert availability[0]["fields"] == {"x": "kotlin.Float", "y": "kotlin.Float"}


def test_server_mode_rejects_datasets():
  with pytest.raises(Exception, match="only for simulation"):
    Client(server="http://localhost:1", datasets=[{"name": "X"}])


def test_simulation_mode_requires_datasets():
  with pytest.raises(Exception, match="needs datasets"):
    Client()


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
