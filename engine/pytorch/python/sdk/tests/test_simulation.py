"""Typed simulation configuration + lifecycle, without launching a real JAR."""

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

import pytest

import ifed
from ifed import AgentGroup, ConfigurationError, InlineRecords, LocalData, Simulation, UrlData
from ifed.simulation import build_simulation_groups


# ---- typed dataset sources -> simulation.yaml vocabulary ----

def test_inline_records_serialize_with_schema_and_values():
  ds = InlineRecords("Points", {"x": "float32"}, [{"x": 1.0}, {"x": 2.0}], limit=10)
  assert ds._to_dict() == {
    "name": "Points", "schema": {"x": "float32"}, "values": [{"x": 1.0}, {"x": 2.0}], "limit": 10,
  }


def test_inline_records_require_nonempty_schema():
  with pytest.raises(ValueError, match="schema"):
    InlineRecords("Points", {}, [{"x": 1.0}])


def test_inline_records_reject_non_json_values():
  import torch
  with pytest.raises(ValueError, match="JSON-compatible"):
    InlineRecords("Points", {"x": "float32"}, [{"x": torch.zeros(1)}])


def test_local_data_freezes_relative_path_against_cwd(tmp_path, monkeypatch):
  (tmp_path / "data.parquet").write_bytes(b"")
  monkeypatch.chdir(tmp_path)
  ds = LocalData("Points", "data.parquet", format="parquet")
  # Resolved to an absolute path at construction, independent of later chdir.
  assert ds.path == str((tmp_path / "data.parquet").resolve())
  assert ds._to_dict()["format"] == "parquet"


def test_url_data_rejects_ifed_format():
  with pytest.raises(ValueError, match="ifed"):
    UrlData("Points", "https://example.com/d", format="ifed")


def test_url_data_serializes():
  ds = UrlData("Points", "https://example.com/d.parquet", format="parquet", limit=5)
  assert ds._to_dict() == {
    "name": "Points", "url": "https://example.com/d.parquet", "format": "parquet", "limit": 5,
  }


def test_dataset_rejects_non_positive_limit():
  with pytest.raises(ValueError, match="limit"):
    InlineRecords("Points", {"x": "float32"}, [{"x": 1.0}], limit=0)


def test_agent_group_serializes_effective_standalone_settings():
  group = AgentGroup(
    [InlineRecords("Points", {"x": "float32"}, [{"x": 1.0}])],
    instances=3, population="/hive", split=True, version="1.0.0",
  )
  assert group._to_dict() == {
    "datasets": [{"name": "Points", "schema": {"x": "float32"}, "values": [{"x": 1.0}]}],
    "population": "/hive",
    "instances": 3,
    "split": True,
    "version": "1.0.0",
  }


def test_agent_group_requires_datasets():
  with pytest.raises(ValueError, match="datasets"):
    AgentGroup([])


def test_build_simulation_groups_matches_standalone_parse_agents_form():
  groups = build_simulation_groups([
    AgentGroup([LocalData("A", "/abs/a.parquet")], instances=2, split=True),
    AgentGroup([UrlData("B", "https://x/y.safetensors", format="safetensors")]),
  ])
  assert groups[0]["instances"] == 2 and groups[0]["split"] is True
  assert groups[0]["datasets"][0] == {"name": "A", "path": "/abs/a.parquet"}
  assert groups[1]["datasets"][0]["url"] == "https://x/y.safetensors"


# ---- lifecycle (fake simulator; no JAR) ----

class _FakeSim:
  """Stands in for LocalSimulator; serves the driver cancel endpoint so cleanup
  can exercise the real cancellation path."""

  instances = []

  def __init__(self, yaml_path, *, work_dir=None, startup_timeout=300):
    self.yaml_path = yaml_path
    self.closed = False
    self.cancelled = []
    handler = self._handler()
    self._server = ThreadingHTTPServer(("127.0.0.1", 0), handler)
    self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)
    self._thread.start()
    self.endpoint = f"http://127.0.0.1:{self._server.server_port}"
    _FakeSim.instances.append(self)

  def _handler(self):
    sim = self

    class H(BaseHTTPRequestHandler):
      def log_message(self, *a):
        pass

      def do_GET(self):
        if self.path.startswith("/driver/v1/uploads"):
          from urllib.parse import parse_qs, urlparse
          targets = parse_qs(urlparse(self.path).query)["target"]
          self._send({"storage": {"type": "Http", "endpoint": sim.endpoint + "/b"},
                      "uploads": {t: {"path": t, "uploadUri": t} for t in targets}})
        else:
          self.send_error(404)

      def do_POST(self):
        length = int(self.headers.get("Content-Length", 0))
        self.rfile.read(length)
        if self.path == "/driver/v1/tasks":
          self._send({"taskId": "task-x"})
        elif self.path.endswith(":cancel"):
          sim.cancelled.append(self.path.split("/")[4].split(":")[0])
          self._send({"taskId": "task-x"})
        else:
          self.send_error(404)

      def _send(self, obj):
        raw = json.dumps(obj).encode()
        self.send_response(200)
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    return H

  def start(self):
    return self

  def close(self):
    self.closed = True
    self._server.shutdown()


@pytest.fixture(autouse=True)
def _fake_simulator(monkeypatch):
  _FakeSim.instances = []
  monkeypatch.setattr("ifed.simulation.LocalSimulator", _FakeSim)
  yield


def test_simulation_generates_yaml_and_cleans_up(tmp_path):
  groups = [AgentGroup([InlineRecords("Points", {"x": "float32"}, [{"x": 1.0}])])]
  with Simulation(groups) as sim:
    config_dir = sim._config_dir
    assert (config_dir / "simulation.yaml").is_file()
    assert sim.endpoint.startswith("http://127.0.0.1:")
    fake = _FakeSim.instances[0]
  # On exit: server stopped and generated config deleted.
  assert fake.closed is True
  assert not config_dir.exists()


def test_simulation_cancels_tasks_created_through_its_clients(tmp_path):
  groups = [AgentGroup([InlineRecords("Points", {"x": "float32"}, [{"x": 1.0}])])]
  with Simulation(groups) as sim:
    fake = _FakeSim.instances[0]
    c1 = sim.client()
    c2 = sim.client()  # multiple clients allowed
    assert c1.endpoint == c2.endpoint == sim.endpoint
    c1._created_task_ids.append("task-a")
    c2._created_task_ids.append("task-b")
  assert set(fake.cancelled) == {"task-a", "task-b"}


def test_simulation_rejected_under_active_ifed_run(monkeypatch):
  monkeypatch.setenv("IFED_RUN_ACTIVE", "1")
  with pytest.raises(ConfigurationError, match="ifed run"):
    Simulation([AgentGroup([InlineRecords("Points", {"x": "float32"}, [{"x": 1.0}])])])


def test_public_simulation_exports():
  for name in ("Simulation", "AgentGroup", "InlineRecords", "LocalData", "UrlData"):
    assert hasattr(ifed, name)
