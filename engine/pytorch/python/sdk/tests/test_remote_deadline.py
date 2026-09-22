"""A wait's total budget covers transport, retries, and authentication."""

import http.server
from http.client import IncompleteRead
import io
import json
import threading
import time
from contextlib import contextmanager

import pytest

from ifed.remote import _auth, _deadline, _http
from ifed.remote._task import Task


@contextmanager
def server(respond):
  requests = []
  stopped = threading.Event()

  class Handler(http.server.BaseHTTPRequestHandler):
    def handle_request(self):
      requests.append(self.path)
      try:
        respond(self, stopped)
      except (BrokenPipeError, ConnectionResetError):
        pass

    do_GET = do_POST = handle_request

    def log_message(self, *args):
      pass

  httpd = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
  worker = threading.Thread(target=lambda: httpd.serve_forever(poll_interval=0.01), daemon=True)
  worker.start()
  try:
    yield f"http://127.0.0.1:{httpd.server_port}", requests
  finally:
    stopped.set()
    httpd.shutdown()
    httpd.server_close()
    worker.join(timeout=2)


def reply(handler, body, status=200):
  handler.send_response(status)
  handler.end_headers()
  handler.wfile.write(json.dumps(body).encode())


def task(endpoint, tmp_path):
  return Task(task_id="t1", driver=_http.Driver(endpoint), work_dir=str(tmp_path),
              prepare=None, keep=True, cancel_on_exit=False)


def assert_wait_times_out(handle, *, timeout=0.15, poll=0):
  started = time.monotonic()
  with pytest.raises(TimeoutError, match="stopped waiting for task t1"):
    handle.wait(timeout=timeout, poll=poll)
  assert time.monotonic() - started < 0.6


def test_wait_deadline_bounds_slow_response_headers(tmp_path):
  def respond(handler, stopped):
    stopped.wait(2)
    reply(handler, {"result": None})

  with server(respond) as (endpoint, requests), task(endpoint, tmp_path) as handle:
    assert_wait_times_out(handle)
    assert requests == ["/driver/v1/tasks/t1"]


@pytest.mark.parametrize("status", [200, 503])
def test_wait_deadline_bounds_a_trickling_success_or_error_body(tmp_path, status):
  disconnected = threading.Event()

  def respond(handler, stopped):
    handler.send_response(status)
    handler.end_headers()
    try:
      for byte in b'{"result": null, "padding": "' + b'x' * 100 + b'"}':
        handler.wfile.write(bytes([byte]))
        handler.wfile.flush()
        if stopped.wait(0.02):
          break
    finally:
      disconnected.set()

  with server(respond) as (endpoint, requests), task(endpoint, tmp_path) as handle:
    assert_wait_times_out(handle)
    assert disconnected.wait(1)
    assert requests == ["/driver/v1/tasks/t1"]
    assert handle._last_status is None


def test_wait_deadline_bounds_connection_setup_that_ignores_socket_timeout(monkeypatch, tmp_path):
  release = threading.Event()
  finished = threading.Event()

  def blocked_open(request, timeout):
    try:
      release.wait(2)
      return io.BytesIO(b'{"result": {"ready": true}}')
    finally:
      finished.set()

  monkeypatch.setattr(_http._OPENER, "open", blocked_open)
  with task("http://driver.invalid", tmp_path) as handle:
    try:
      assert_wait_times_out(handle)
      assert not finished.is_set()
    finally:
      release.set()
      assert finished.wait(1)
    assert handle._last_status is None


def test_retry_backoff_uses_remaining_budget_and_starts_no_late_request(tmp_path):
  with server(lambda h, _: reply(h, {}, status=503)) as (endpoint, requests):
    with task(endpoint, tmp_path) as handle:
      assert_wait_times_out(handle)
    assert requests == ["/driver/v1/tasks/t1"]


def test_poll_sleep_uses_remaining_budget_and_task_can_be_waited_again(tmp_path):
  complete = threading.Event()

  def respond(handler, _):
    reply(handler, {"result": {"ready": True} if complete.is_set() else None})

  with server(respond) as (endpoint, requests), task(endpoint, tmp_path) as handle:
    assert_wait_times_out(handle, poll=10)
    assert requests == ["/driver/v1/tasks/t1"]
    complete.set()
    assert handle.wait(timeout=1) is handle
    assert len(requests) == 2


@pytest.fixture
def auth_cache(monkeypatch, tmp_path):
  path = tmp_path / "credentials.json"
  monkeypatch.setattr(_auth, "credentials_path", lambda: str(path))
  monkeypatch.setattr(_auth, "_show_link", lambda url: None)
  return path


def test_wait_deadline_bounds_device_login_without_starting_a_token_poll(monkeypatch, tmp_path, auth_cache):
  def respond(handler, _):
    if handler.path == "/device":
      reply(handler, {"device_code": "device", "user_code": "code", "interval": 5,
                      "expires_in": 1800, "verification_url": "https://example.test"})
    else:
      reply(handler, {}, status=401)

  with server(respond) as (endpoint, requests), task(endpoint, tmp_path) as handle:
    monkeypatch.setattr(_auth, "DEVICE_CODE_URL", endpoint + "/device")
    monkeypatch.setattr(_auth, "TOKEN_URL", endpoint + "/token")
    assert_wait_times_out(handle)
    assert requests == ["/driver/v1/tasks/t1", "/device"]
    assert not auth_cache.exists()


def test_wait_deadline_bounds_token_refresh_without_replacing_cached_credentials(
  monkeypatch, tmp_path, auth_cache,
):
  cached = {"id_token": "expired", "access_token": "old", "refresh_token": "refresh",
            "expiry": "2000-01-01T00:00:00Z"}
  _auth.save(cached)

  def respond(handler, stopped):
    if handler.path == "/token":
      stopped.wait(2)
      reply(handler, {"id_token": "late", "access_token": "late", "expires_in": 3600})
    else:
      reply(handler, {}, status=401)

  with server(respond) as (endpoint, requests), task(endpoint, tmp_path) as handle:
    monkeypatch.setattr(_auth, "TOKEN_URL", endpoint + "/token")
    assert_wait_times_out(handle)
    assert requests == ["/driver/v1/tasks/t1", "/token"]
  assert json.loads(auth_cache.read_text()) == cached


def test_authentication_time_reduces_the_next_status_request_budget(monkeypatch, tmp_path, auth_cache):
  clock = {"now": 0.0}
  timeouts = []
  original = _http._read

  def read(request, timeout, **kwargs):
    timeouts.append(timeout)
    return original(request, timeout, **kwargs)

  def bearer(*, deadline):
    clock["now"] += 0.4
    return "token"

  def respond(handler, _):
    if handler.headers.get("Authorization"):
      reply(handler, {"result": {"ready": True}})
    else:
      reply(handler, {}, status=401)

  monkeypatch.setattr(_deadline.time, "monotonic", lambda: clock["now"])
  monkeypatch.setattr(_http, "_read", read)
  monkeypatch.setattr(_auth, "bearer", bearer)
  with server(respond) as (endpoint, requests), task(endpoint, tmp_path) as handle:
    assert handle.wait(timeout=1) is handle
    assert timeouts == pytest.approx([1, 0.6])
    assert len(requests) == 2


@pytest.mark.parametrize("kwargs", [
  {"timeout": -1}, {"timeout": float("nan")}, {"timeout": float("inf")},
  {"poll": -1}, {"poll": float("nan")}, {"poll": float("inf")},
])
def test_wait_rejects_invalid_time_settings_before_network_io(tmp_path, kwargs):
  with task("http://driver.invalid", tmp_path) as handle:
    with pytest.raises(ValueError, match="finite and nonnegative"):
      handle.wait(**kwargs)


def test_zero_timeout_starts_no_request(monkeypatch, tmp_path):
  monkeypatch.setattr(_http._OPENER, "open", lambda *a, **kw: pytest.fail("unexpected request"))
  with task("http://driver.invalid", tmp_path) as handle:
    assert_wait_times_out(handle, timeout=0)


@pytest.mark.parametrize("timeout", [None, 1])
def test_truncated_response_is_rejected_with_or_without_a_deadline(tmp_path, timeout):
  def respond(handler, _):
    handler.send_response(200)
    handler.send_header("Content-Length", "100")
    handler.end_headers()
    handler.wfile.write(b'{"result": {"ready": true}}')

  with server(respond) as (endpoint, requests), task(endpoint, tmp_path) as handle:
    with pytest.raises(IncompleteRead):
      handle.wait(timeout=timeout)
    assert requests == ["/driver/v1/tasks/t1"]
    assert handle._last_status is None
