"""Reporting-protocol client tests against a scripted fake runner (sockets only)."""

import socket
import threading

import pytest

from ifed._reporting import (
  MAX_METRIC_BYTES,
  Reporter,
  _read_frame,
  _write_frame,
  active_reporter,
  reset_active_reporter_for_tests,
)
from ifed.errors import ReporterUnavailableError


class FakeRunner:
  """Accepts one connection, performs the handshake, and answers events per a
  small policy: ack by default, nack a named event type, or reply a bad version."""

  def __init__(self, *, server_version=(1, 0), nack=None, nack_reason="rejected"):
    self.server_version = server_version
    self.nack = nack
    self.nack_reason = nack_reason
    self.token = None
    self.events = []
    self.metrics = []
    self._srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    self._srv.bind(("127.0.0.1", 0))
    self._srv.listen(1)
    self.port = self._srv.getsockname()[1]
    self._thread = threading.Thread(target=self._serve, daemon=True)
    self._thread.start()

  def _serve(self):
    try:
      conn, _ = self._srv.accept()
    except OSError:
      return
    with conn:
      try:
        hello = _read_frame(conn)
        self.token = hello.get("token")
        _write_frame(conn, {"type": "hello-ack", "version": list(self.server_version)})
        while True:
          frame = _read_frame(conn)
          if frame.get("type") == "metric":
            self.metrics.append(frame)
            continue
          self.events.append(frame)
          if self.nack is not None and frame.get("type") == self.nack:
            _write_frame(conn, {"type": "nack", "eventId": frame["eventId"], "reason": self.nack_reason})
          else:
            _write_frame(conn, {"type": "ack", "eventId": frame["eventId"]})
      except (ReporterUnavailableError, OSError):
        return

  def close(self):
    try:
      self._srv.close()
    except OSError:
      pass


@pytest.fixture(autouse=True)
def _reset_reporter():
  reset_active_reporter_for_tests()
  yield
  reset_active_reporter_for_tests()


def test_handshake_and_acked_event():
  runner = FakeRunner()
  reporter = Reporter("127.0.0.1", runner.port, "tok")
  try:
    assert runner.token == "tok"
    ack = reporter.send_event("task-created", {"taskId": "task-1"})
    assert ack["type"] == "ack"
    assert runner.events[0]["type"] == "task-created"
    assert runner.events[0]["seq"] == 1 and runner.events[0]["eventId"]
  finally:
    reporter.close()
    runner.close()


def test_sequence_numbers_are_monotonic():
  runner = FakeRunner()
  reporter = Reporter("127.0.0.1", runner.port, "tok")
  try:
    reporter.send_event("round-submitted", {"round": 1})
    reporter.send_event("round-ready", {"round": 1})
    assert [e["seq"] for e in runner.events] == [1, 2]
  finally:
    reporter.close()
    runner.close()


def test_version_mismatch_fails_handshake():
  runner = FakeRunner(server_version=(2, 0))
  with pytest.raises(ReporterUnavailableError, match="version mismatch"):
    Reporter("127.0.0.1", runner.port, "tok")
  runner.close()


def test_nack_is_returned_not_raised():
  runner = FakeRunner(nack="task-create-intent", nack_reason="endpoint-mismatch")
  reporter = Reporter("127.0.0.1", runner.port, "tok")
  try:
    ack = reporter.send_event("task-create-intent", {"endpoint": "http://x"})
    assert ack["type"] == "nack" and ack["reason"] == "endpoint-mismatch"
  finally:
    reporter.close()
    runner.close()


def test_connection_failure_raises():
  # Nothing is listening on this port.
  sock = socket.socket()
  sock.bind(("127.0.0.1", 0))
  free_port = sock.getsockname()[1]
  sock.close()
  with pytest.raises(ReporterUnavailableError):
    Reporter("127.0.0.1", free_port, "tok")


def test_oversized_event_frame_is_rejected():
  runner = FakeRunner()
  reporter = Reporter("127.0.0.1", runner.port, "tok")
  try:
    with pytest.raises(ReporterUnavailableError, match="exceeds"):
      reporter.send_event("task-created", {"blob": "x" * (65 * 1024)})
  finally:
    reporter.close()
    runner.close()


def test_metrics_are_bounded_and_optional():
  runner = FakeRunner()
  reporter = Reporter("127.0.0.1", runner.port, "tok")
  try:
    assert reporter.metric({"loss": 0.5}) is True
    # Oversized metric is rejected (not queued).
    assert reporter.metric({"blob": "y" * (MAX_METRIC_BYTES + 1)}) is False
  finally:
    reporter.close()
    runner.close()


def test_active_reporter_is_none_without_env(monkeypatch):
  monkeypatch.delenv("IFED_RUN_REPORT", raising=False)
  monkeypatch.delenv("IFED_RUN_TOKEN", raising=False)
  assert active_reporter() is None


def test_active_reporter_connects_from_env(monkeypatch):
  runner = FakeRunner()
  monkeypatch.setenv("IFED_RUN_REPORT", f"127.0.0.1:{runner.port}")
  monkeypatch.setenv("IFED_RUN_TOKEN", "envtok")
  try:
    reporter = active_reporter()
    assert reporter is not None
    assert active_reporter() is reporter  # cached
    assert runner.token == "envtok"
  finally:
    reset_active_reporter_for_tests()
    runner.close()
