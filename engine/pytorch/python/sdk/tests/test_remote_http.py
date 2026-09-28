import hashlib
import http.server
import json
import pathlib
import socket
import threading
import urllib.error

import pytest

from ifed.remote import _deadline, _http
from ifed.remote._http import Driver, DriverError


class _Response:
  def __init__(self, status=200, body=b"", headers=None):
    self.status = status
    self.body = body
    self.headers = headers or {}


class _StubServer:
  """A local HTTP stub: pops one canned response per request, records what it received."""

  def __init__(self):
    self.requests = []
    self._responses = []
    server = self

    class Handler(http.server.BaseHTTPRequestHandler):
      def _handle(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else b""
        server.requests.append({
          "method": self.command,
          "path": self.path,
          "headers": {key.lower(): value for key, value in self.headers.items()},
          "body": body,
        })
        response = server._responses.pop(0) if server._responses else _Response(200, b"{}")
        self.send_response(response.status)
        for name, value in response.headers.items():
          self.send_header(name, value)
        self.end_headers()
        self.wfile.write(response.body)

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

  def queue(self, *responses):
    self._responses.extend(responses)

  def close(self):
    self._httpd.shutdown()
    self._httpd.server_close()
    self._thread.join(timeout=2)


@pytest.fixture
def stub_server():
  server = _StubServer()
  yield server
  server.close()


@pytest.fixture
def other_server():
  server = _StubServer()
  yield server
  server.close()


@pytest.fixture(autouse=True)
def no_real_sleep(monkeypatch):
  # every test in this file is deterministic; only the dedicated backoff tests assert on the delay
  monkeypatch.setattr(_deadline.time, "sleep", lambda seconds: None)


# --- retry policy: which statuses retry, which don't, and how many attempts are made ---

@pytest.mark.parametrize("status", [408, 429, 500, 502, 503, 504])
def test_json_retries_a_transient_status_then_succeeds(stub_server, status):
  stub_server.queue(_Response(status, b"slow down"), _Response(200, json.dumps({"ok": True}).encode()))
  driver = Driver(stub_server.endpoint)
  assert driver.status("task-1") == {"ok": True}
  assert len(stub_server.requests) == 2


@pytest.mark.parametrize("status", [400, 404, 409])
def test_json_does_not_retry_a_non_retriable_status(stub_server, status):
  stub_server.queue(_Response(status, b"bad"))
  driver = Driver(stub_server.endpoint)
  with pytest.raises(DriverError) as excinfo:
    driver.status("task-1")
  assert excinfo.value.status == status
  assert excinfo.value.url == stub_server.endpoint + "/driver/v1/tasks/task-1"
  assert len(stub_server.requests) == 1


def test_json_gives_up_after_the_maximum_number_of_attempts(stub_server):
  stub_server.queue(*[_Response(500, b"err")] * 10)
  driver = Driver(stub_server.endpoint)
  with pytest.raises(DriverError):
    driver.status("task-1")
  assert len(stub_server.requests) == _http.MAX_ATTEMPTS


# --- a create carries an idempotency key, so retrying it is safe ---

def test_create_task_retries_and_repeats_the_same_idempotency_key(stub_server):
  """The driver dedupes on the key, so the retry lands on the task the first attempt made."""
  stub_server.queue(
    _Response(503, b"gateway"), _Response(200, json.dumps({"taskId": "t-1"}).encode()),
  )
  driver = Driver(stub_server.endpoint)
  assert driver.create_task({"population": "/hive"}) == {"taskId": "t-1"}
  keys = [request["headers"]["idempotency-key"] for request in stub_server.requests]
  assert len(keys) == 2
  assert keys[0] == keys[1], "a retry that changes the key is a second task"
  assert keys[0]


def test_two_creates_send_two_different_keys(stub_server):
  stub_server.queue(
    _Response(200, json.dumps({"taskId": "t-1"}).encode()),
    _Response(200, json.dumps({"taskId": "t-2"}).encode()),
  )
  driver = Driver(stub_server.endpoint)
  driver.create_task({"population": "/hive"})
  driver.create_task({"population": "/hive"})
  first, second = (request["headers"]["idempotency-key"] for request in stub_server.requests)
  assert first != second, "two logical creates must be two tasks"


def test_a_create_whose_response_is_lost_is_sent_again_under_the_same_key(monkeypatch):
  """A read timeout says nothing about whether the driver accepted the request."""
  keys = []

  def timed_out(request, timeout, **kwargs):
    keys.append(request.get_header(_http.IDEMPOTENCY_KEY_HEADER))
    raise TimeoutError("read timed out")

  monkeypatch.setattr(_http, "_read", timed_out)
  with pytest.raises(DriverError, match=f"after {_http.MAX_ATTEMPTS} attempts"):
    Driver("http://driver.invalid").create_task({"population": "/hive"})
  assert len(keys) == _http.MAX_ATTEMPTS
  assert len(set(keys)) == 1, "every attempt must repeat the first attempt's key"


def test_create_iteration_retries_without_a_key(stub_server):
  """afterIteration is the precondition that dedupes an iteration create; no key is needed."""
  stub_server.queue(
    _Response(503, b"gateway"), _Response(200, json.dumps({"iterationNumber": 2}).encode()),
  )
  driver = Driver(stub_server.endpoint)
  assert driver.create_iteration("task-1", {"afterIteration": 1}) == {"iterationNumber": 2}
  assert len(stub_server.requests) == 2
  assert "idempotency-key" not in stub_server.requests[0]["headers"]


@pytest.mark.parametrize("call", [
  lambda driver: driver.validate_task({"population": "/hive"}),
  lambda driver: driver.cancel("task-1"),
  lambda driver: driver.cancel_iteration("task-1", 3),
])
def test_a_post_that_creates_nothing_carries_no_key(stub_server, call):
  stub_server.queue(_Response(503, b"gateway"), _Response(200, b"{}"))
  assert call(Driver(stub_server.endpoint)) == {}
  assert len(stub_server.requests) == 2
  assert "idempotency-key" not in stub_server.requests[0]["headers"]


# --- backoff: grows geometrically, capped at 8s, small jitter added ---

def test_backoff_delay_grows_geometrically_and_caps_at_eight_seconds(monkeypatch):
  delays = []
  monkeypatch.setattr(_deadline.time, "sleep", lambda seconds: delays.append(seconds))
  monkeypatch.setattr(_http.random, "randint", lambda a, b: 0)
  for attempt in range(1, 7):
    _http._backoff(attempt)
  assert delays == [0.5, 1.0, 2.0, 4.0, 8.0, 8.0]


def test_backoff_jitter_never_exceeds_250ms(monkeypatch):
  delays = []
  monkeypatch.setattr(_deadline.time, "sleep", lambda seconds: delays.append(seconds))
  for _ in range(50):
    _http._backoff(1)
  assert all(0.5 <= delay <= 0.75 for delay in delays)


# --- transient network errors (not HTTP statuses) are retried the same way ---

def test_url_error_is_retried_then_succeeds():
  calls = {"n": 0}

  def flaky():
    calls["n"] += 1
    if calls["n"] < 3:
      raise urllib.error.URLError("boom")
    return b'{"ok": true}'

  result = _http._with_retry("GET test", flaky)
  assert calls["n"] == 3
  assert result == b'{"ok": true}'


def test_socket_timeout_is_retried_then_succeeds():
  calls = {"n": 0}

  def flaky():
    calls["n"] += 1
    if calls["n"] < 2:
      raise socket.timeout("timed out")
    return b'{"ok": true}'

  result = _http._with_retry("GET test", flaky)
  assert calls["n"] == 2
  assert result == b'{"ok": true}'


def test_transient_error_gives_up_after_max_attempts():
  def always_fails():
    raise urllib.error.URLError("boom")

  with pytest.raises(DriverError, match=f"after {_http.MAX_ATTEMPTS} attempts"):
    _http._with_retry("GET test", always_fails)


# --- resolve_uri(): signed URIs are relative to the storage endpoint ---

def test_resolve_uri_joins_a_relative_path_and_query_onto_the_endpoint():
  storage = {"type": "Http", "endpoint": "http://storage.example:8080"}
  resolved = _http.resolve_uri(storage, "objects/abc123?sig=xyz&exp=999")
  assert resolved == "http://storage.example:8080/objects/abc123?sig=xyz&exp=999"


def test_with_override_leaves_storage_alone_without_the_env(monkeypatch):
  monkeypatch.delenv("IFED_STORAGE_TYPE", raising=False)
  storage = {"type": "Http", "endpoint": "http://artifact-storage:8000"}
  assert _http.with_override(storage) == storage


def test_with_override_retargets_the_endpoint_and_keeps_the_declared_host(monkeypatch):
  monkeypatch.setenv("IFED_STORAGE_TYPE", "http")
  monkeypatch.setenv("IFED_STORAGE_HTTP_ENDPOINT", "http://localhost:15003")
  storage = {"type": "Http", "endpoint": "http://artifact-storage:8000"}
  assert _http.with_override(storage) == {
    "type": "Http", "endpoint": "http://localhost:15003", "hostHeader": "artifact-storage:8000",
  }


def test_with_override_keeps_a_host_header_the_driver_already_declared(monkeypatch):
  monkeypatch.setenv("IFED_STORAGE_TYPE", "http")
  monkeypatch.setenv("IFED_STORAGE_HTTP_ENDPOINT", "http://localhost:15003")
  storage = {"type": "Http", "endpoint": "http://artifact-storage:8000", "hostHeader": "signed.test"}
  assert _http.with_override(storage)["hostHeader"] == "signed.test"


def test_with_override_ignores_a_storage_the_python_client_does_not_retarget(monkeypatch):
  monkeypatch.setenv("IFED_STORAGE_TYPE", "http")
  monkeypatch.setenv("IFED_STORAGE_HTTP_ENDPOINT", "http://localhost:15003")
  storage = {"type": "Fs", "rootDir": "/data"}
  assert _http.with_override(storage) == storage


def test_with_override_demands_an_endpoint(monkeypatch):
  monkeypatch.setenv("IFED_STORAGE_TYPE", "http")
  monkeypatch.delenv("IFED_STORAGE_HTTP_ENDPOINT", raising=False)
  with pytest.raises(DriverError, match="IFED_STORAGE_HTTP_ENDPOINT"):
    _http.with_override({"type": "Http", "endpoint": "http://artifact-storage:8000"})


def test_resolve_uri_rejects_a_non_http_storage_type():
  storage = {"type": "Gcs", "bucket": "x"}
  with pytest.raises(DriverError, match="Gcs"):
    _http.resolve_uri(storage, "some/path")


def test_resolve_uri_rejects_gcs_storage_even_for_an_absolute_uri():
  storage = {"type": "Gcs", "bucket": "x"}
  with pytest.raises(DriverError, match="Gcs"):
    _http.resolve_uri(storage, "https://storage.googleapis.com/x")


def test_resolve_uri_rejects_fs_storage_even_for_an_absolute_uri():
  storage = {"type": "Fs", "root": "/data"}
  with pytest.raises(DriverError, match="Fs"):
    _http.resolve_uri(storage, "https://storage.googleapis.com/x")


def test_resolve_uri_rejects_a_file_scheme_uri():
  storage = {"type": "Http", "endpoint": "http://storage.example"}
  with pytest.raises(DriverError):
    _http.resolve_uri(storage, "file:///etc/passwd")


def test_resolve_uri_rejects_an_absolute_uri_on_a_different_host():
  storage = {"type": "Http", "endpoint": "http://storage.example"}
  with pytest.raises(DriverError):
    _http.resolve_uri(storage, "https://evil.test/x")


def test_resolve_uri_neutralizes_a_protocol_relative_uri_via_lstrip():
  # not rejected: uri.lstrip("/") strips the leading "//" before the join, landing under our own host
  storage = {"type": "Http", "endpoint": "https://storage.test/artifacts"}
  resolved = _http.resolve_uri(storage, "//evil.test/x")
  assert resolved == "https://storage.test/artifacts/evil.test/x"


def test_resolve_uri_rejects_a_dot_dot_escaping_path():
  storage = {"type": "Http", "endpoint": "https://storage.test/artifacts"}
  with pytest.raises(DriverError):
    _http.resolve_uri(storage, "../../etc/passwd")


def test_resolve_uri_accepts_a_realistically_shaped_gcs_v4_signed_uri():
  # GcsBucket.makeSignUrl returns exactly rawPath + "?" + rawQuery
  signed = (
    "/artifacts/tasks/x/model.pt?X-Goog-Algorithm=GOOG4-RSA-SHA256"
    "&X-Goog-Credential=svc%40proj.iam.gserviceaccount.com%2F20260821%2Fauto%2Fstorage%2Fgoog4_request"
    "&X-Goog-Date=20260821T000000Z&X-Goog-Expires=604800"
    "&X-Goog-SignedHeaders=host&X-Goog-Signature=deadbeef"
  )
  storage = {"type": "Http", "endpoint": "https://storage.test"}
  assert _http.resolve_uri(storage, signed) == "https://storage.test" + signed


# --- upload(): PUTs to the signed URI, checksums the local file, honours a Host override ---

def test_upload_puts_to_the_resolved_signed_uri_not_a_driver_supplied_path(stub_server, tmp_path):
  path = tmp_path / "artifact.bin"
  path.write_bytes(b"payload-bytes")
  storage = {"type": "Http", "endpoint": stub_server.endpoint}
  stub_server.queue(_Response(200, b""))
  digest = _http.upload(storage, str(path), "signed/upload/target?sig=abc123")
  assert stub_server.requests[0]["path"] == "/signed/upload/target?sig=abc123"
  assert digest == _http.checksum(str(path))


def test_upload_sends_host_header_when_storage_specifies_one(stub_server, tmp_path):
  path = tmp_path / "artifact.bin"
  path.write_bytes(b"hello world")
  storage = {"type": "Http", "endpoint": stub_server.endpoint, "hostHeader": "gcs-emulator.internal"}
  stub_server.queue(_Response(200, b""))
  _http.upload(storage, str(path), "objects/artifact.bin")
  assert stub_server.requests[0]["headers"]["host"] == "gcs-emulator.internal"


# --- download(): verifies checksum, raises on mismatch, skips when the ref carries none ---

def test_download_verifies_checksum_and_writes_the_file_on_a_match(stub_server, tmp_path):
  content = b"artifact-content"
  storage = {"type": "Http", "endpoint": stub_server.endpoint}
  stub_server.queue(_Response(200, content))
  target = tmp_path / "out.bin"
  ref = {"path": "objects/x?sig=abc", "checksum": hashlib.sha256(content).hexdigest()}
  _http.download(storage, ref, str(target))
  assert target.read_bytes() == content


def test_download_raises_on_checksum_mismatch(stub_server, tmp_path):
  storage = {"type": "Http", "endpoint": stub_server.endpoint}
  stub_server.queue(_Response(200, b"actual-bytes"))
  target = tmp_path / "out.bin"
  ref = {"path": "objects/x", "checksum": "0" * 64}
  with pytest.raises(DriverError, match="Checksum mismatch"):
    _http.download(storage, ref, str(target))


def test_download_skips_verification_when_checksum_is_empty(stub_server, tmp_path):
  storage = {"type": "Http", "endpoint": stub_server.endpoint}
  stub_server.queue(_Response(200, b"whatever-bytes"))
  target = tmp_path / "out.bin"
  ref = {"path": "objects/x", "checksum": ""}
  _http.download(storage, ref, str(target))
  assert target.read_bytes() == b"whatever-bytes"


def test_download_sends_host_header_when_storage_specifies_one(stub_server, tmp_path):
  storage = {"type": "Http", "endpoint": stub_server.endpoint, "hostHeader": "gcs-emulator.internal"}
  stub_server.queue(_Response(200, b"bytes"))
  target = tmp_path / "out.bin"
  _http.download(storage, {"path": "objects/x", "checksum": ""}, str(target))
  assert stub_server.requests[0]["headers"]["host"] == "gcs-emulator.internal"


# --- safe_uri(): a signed query string never reaches a log line or an error message ---

def test_safe_uri_strips_the_query_string():
  assert _http.safe_uri("https://storage.example/objects/x?sig=SECRET&exp=1") == \
    "https://storage.example/objects/x"


def test_safe_uri_leaves_a_uri_without_a_query_untouched():
  assert _http.safe_uri("https://storage.example/objects/x") == "https://storage.example/objects/x"


def test_upload_error_message_never_contains_the_signed_query(stub_server, tmp_path):
  storage = {"type": "Http", "endpoint": stub_server.endpoint}
  path = tmp_path / "artifact.bin"
  path.write_bytes(b"x")
  stub_server.queue(*[_Response(500, b"boom")] * _http.MAX_ATTEMPTS)
  with pytest.raises(DriverError) as excinfo:
    _http.upload(storage, str(path), "objects/artifact?sig=SUPER_SECRET_TOKEN")
  assert "SUPER_SECRET_TOKEN" not in str(excinfo.value)


# --- Driver._json(): the lazy auth ladder ---

def test_json_never_authenticates_when_no_401_ever_occurs(stub_server, monkeypatch):
  def boom():
    raise AssertionError("auth must not be attempted when no 401 occurs")

  monkeypatch.setattr(_http._auth, "bearer", boom)
  stub_server.queue(_Response(200, json.dumps({"ok": True}).encode()))
  driver = Driver(stub_server.endpoint)
  assert driver.status("task-1") == {"ok": True}
  assert len(stub_server.requests) == 1
  assert "authorization" not in stub_server.requests[0]["headers"]


def test_json_authenticates_on_the_first_401_then_succeeds(stub_server, monkeypatch):
  monkeypatch.setattr(_http._auth, "bearer", lambda **kwargs: "TOKEN1")
  stub_server.queue(_Response(401, b"unauthorized"), _Response(200, json.dumps({"ok": True}).encode()))
  driver = Driver(stub_server.endpoint)
  assert driver.status("task-1") == {"ok": True}
  assert "authorization" not in stub_server.requests[0]["headers"]
  assert stub_server.requests[1]["headers"]["authorization"] == "Bearer TOKEN1"


def test_json_retries_refreshed_credentials_once_then_fails(stub_server, monkeypatch):
  tokens = iter(["TOKEN1", "TOKEN2"])
  monkeypatch.setattr(_http._auth, "bearer", lambda **kwargs: next(tokens))
  stub_server.queue(_Response(401, b"x"), _Response(401, b"x"), _Response(401, b"x"))
  driver = Driver(stub_server.endpoint)
  with pytest.raises(DriverError) as excinfo:
    driver.status("task-1")
  assert excinfo.value.status == 401
  assert "ifed login" in str(excinfo.value)
  assert len(stub_server.requests) == 3
  assert stub_server.requests[1]["headers"]["authorization"] == "Bearer TOKEN1"
  assert stub_server.requests[2]["headers"]["authorization"] == "Bearer TOKEN2"


# --- misc boundary: an empty JSON body parses as an empty dict, not an error ---

def test_json_response_with_empty_body_parses_as_empty_dict(stub_server):
  stub_server.queue(_Response(204, b""))
  driver = Driver(stub_server.endpoint)
  assert driver.status("task-1") == {}


# --- redirects: the bearer id_token must not follow a driver 302 to another authority ---

def test_redirect_to_another_authority_does_not_carry_the_bearer_token(
  stub_server, other_server, monkeypatch,
):
  monkeypatch.setattr(_http._auth, "bearer", lambda **kwargs: "SECRET_TOKEN")
  stub_server.queue(
    _Response(401, b"unauthorized"),
    _Response(302, b"", headers={"Location": other_server.endpoint + "/driver/v1/tasks/task-1"}),
  )
  other_server.queue(_Response(200, json.dumps({"ok": True}).encode()))
  driver = Driver(stub_server.endpoint)
  assert driver.status("task-1") == {"ok": True}
  assert stub_server.requests[1]["headers"]["authorization"] == "Bearer SECRET_TOKEN"
  assert "authorization" not in other_server.requests[0]["headers"]


def test_redirect_to_the_same_authority_keeps_the_bearer_token(stub_server, monkeypatch):
  monkeypatch.setattr(_http._auth, "bearer", lambda **kwargs: "SECRET_TOKEN")
  stub_server.queue(
    _Response(401, b"unauthorized"),
    _Response(302, b"", headers={"Location": stub_server.endpoint + "/driver/v1/tasks/task-1-moved"}),
    _Response(200, json.dumps({"ok": True}).encode()),
  )
  driver = Driver(stub_server.endpoint)
  assert driver.status("task-1") == {"ok": True}
  assert stub_server.requests[-1]["headers"]["authorization"] == "Bearer SECRET_TOKEN"


# --- Fs storage: `ifed server` roots artifacts in its work dir instead of signing URIs ---

def _fs(root) -> dict:
  return {"type": "Fs", "rootDir": pathlib.Path(root).as_uri()}


def test_resolve_fs_path_parses_the_file_uri_jackson_writes_for_a_path(tmp_path):
  resolved = _http.resolve_fs_path(_fs(tmp_path), "uploads/abc/init_state.pt")
  assert resolved == str((tmp_path / "uploads/abc/init_state.pt").resolve())


def test_resolve_fs_path_accepts_a_plain_root_path(tmp_path):
  storage = {"type": "Fs", "rootDir": str(tmp_path)}
  assert _http.resolve_fs_path(storage, "a/b.pt") == str((tmp_path / "a/b.pt").resolve())


def test_resolve_fs_path_strips_a_query_string(tmp_path):
  resolved = _http.resolve_fs_path(_fs(tmp_path), "uploads/a.pt?sig=xyz")
  assert resolved == str((tmp_path / "uploads/a.pt").resolve())


def test_resolve_fs_path_rejects_a_dot_dot_escaping_path(tmp_path):
  with pytest.raises(DriverError, match="escapes the storage root"):
    _http.resolve_fs_path(_fs(tmp_path / "root"), "../../../etc/passwd")


def test_resolve_fs_path_contains_an_absolute_path_inside_the_root(tmp_path):
  resolved = _http.resolve_fs_path(_fs(tmp_path), "/etc/passwd")
  assert resolved == str((tmp_path / "etc/passwd").resolve())


def test_resolve_fs_path_rejects_a_root_on_another_host(tmp_path):
  with pytest.raises(DriverError, match="not on this machine"):
    _http.resolve_fs_path({"type": "Fs", "rootDir": "file://evil.test/data"}, "a.pt")


@pytest.mark.parametrize("root", [None, "", 17])
def test_resolve_fs_path_rejects_a_missing_or_non_string_root(root):
  with pytest.raises(DriverError, match="no usable rootDir"):
    _http.resolve_fs_path({"type": "Fs", "rootDir": root}, "a.pt")


def test_upload_copies_into_the_fs_root_and_returns_the_checksum(tmp_path):
  source = tmp_path / "artifact.bin"
  source.write_bytes(b"payload-bytes")
  root = tmp_path / "workdir"
  root.mkdir()
  digest = _http.upload(_fs(root), str(source), "uploads/task-1/artifact.bin")
  landed = root / "uploads/task-1/artifact.bin"
  assert landed.read_bytes() == b"payload-bytes"
  assert digest == hashlib.sha256(b"payload-bytes").hexdigest()


def test_download_copies_out_of_the_fs_root_and_verifies_the_checksum(tmp_path):
  root = tmp_path / "workdir"
  (root / "results").mkdir(parents=True)
  (root / "results/state.pt").write_bytes(b"final-state")
  target = tmp_path / "out.pt"
  ref = {"path": "results/state.pt", "checksum": hashlib.sha256(b"final-state").hexdigest()}
  _http.download(_fs(root), ref, str(target))
  assert target.read_bytes() == b"final-state"


def test_download_from_fs_raises_on_checksum_mismatch(tmp_path):
  root = tmp_path / "workdir"
  root.mkdir()
  (root / "state.pt").write_bytes(b"tampered")
  with pytest.raises(DriverError, match="Checksum mismatch"):
    _http.download(_fs(root), {"path": "state.pt", "checksum": "0" * 64}, str(tmp_path / "out.pt"))


@pytest.mark.parametrize("accepted", [True, False])
def test_cached_credentials_authentication(stub_server, monkeypatch, tmp_path, accepted):
  path = tmp_path / "credentials.json"
  monkeypatch.setattr(_http._auth, "credentials_path", lambda: str(path))
  _http._auth.save({"client_id": "client", "client_secret": "secret", "access_token": "access",
                    "id_token": "CACHED", "refresh_token": None, "expiry": "2099-01-01T00:00:00Z"})
  stub_server.queue(_Response(401, b"x"),
                    _Response(200, b'{"ok":true}') if accepted else _Response(401, b"x"))
  driver = Driver(stub_server.endpoint)
  if accepted:
    assert driver.status("t1") == {"ok": True}
  else:
    with pytest.raises(DriverError, match="ifed login"):
      driver.status("t1")
  assert len(stub_server.requests) == 2
  assert stub_server.requests[1]["headers"]["authorization"] == "Bearer CACHED"
