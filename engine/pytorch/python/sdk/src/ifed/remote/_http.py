"""Driver JSON calls and artifact transfer over stdlib urllib, with HttpStorage's retry policy."""

import hashlib
import json
import os
import random
import shutil
import urllib.error
import urllib.parse
import urllib.request
import uuid

from ifed.errors import DriverError
from ifed.remote import _auth
from ifed.remote._deadline import Deadline, DeadlineExceeded

RETRIABLE_STATUSES = frozenset({408, 429, 500, 502, 503, 504})
MAX_ATTEMPTS = 5
BASE_BACKOFF_MS = 500
MAX_BACKOFF_MS = 8000
JSON_TIMEOUT = 30
ARTIFACT_TIMEOUT = 120
CHUNK = 1 << 20
IDEMPOTENCY_KEY_HEADER = "Idempotency-Key"

_TRANSIENT = (urllib.error.URLError, TimeoutError, ConnectionError)


class _AuthorityAwareRedirect(urllib.request.HTTPRedirectHandler):
  """Ktor's HttpRedirect: the bearer never crosses an authority change."""

  def redirect_request(self, req, fp, code, msg, headers, newurl):
    request = super().redirect_request(req, fp, code, msg, headers, newurl)
    if request is not None and _authority(newurl) != _authority(req.full_url):
      _drop_authorization(request)
    return request


_OPENER = urllib.request.build_opener(_AuthorityAwareRedirect)


class Driver:
  """The driver HTTP API. Authenticates lazily: unauthenticated first, then on each 401."""

  def __init__(self, endpoint: str):
    self.endpoint = endpoint.rstrip("/")
    self._token = None

  def validate_task(self, task: dict) -> dict:
    return self._json("POST", "/driver/v1/tasks:validate", task)

  def create_task(self, task: dict) -> dict:
    # one key per logical create, so every retry of it lands on the task the first attempt made
    return self._json(
      "POST", "/driver/v1/tasks", task, headers={IDEMPOTENCY_KEY_HEADER: uuid.uuid4().hex},
    )

  def status(self, task_id: str, *, deadline=None) -> dict:
    return self._json("GET", "/driver/v1/tasks/" + _segment(task_id), deadline=deadline)

  def attachment(self, task_id: str) -> dict:
    return self._json("GET", "/driver/v1/tasks/" + _segment(task_id) + "/attachment")

  def cancel(self, task_id: str, force: bool = False) -> dict:
    return self._json("POST", "/driver/v1/tasks/" + _segment(task_id) + ":cancel", {"force": force})

  def finish(self, task_id: str, after_iteration: int, *, deadline=None) -> dict:
    return self._json("POST", "/driver/v1/tasks/" + _segment(task_id) + ":finish",
                      {"afterIteration": after_iteration}, deadline=deadline)

  def uploads(self, targets) -> dict:
    query = urllib.parse.urlencode([("target", name) for name in targets])
    return self._json("GET", "/driver/v1/uploads?" + query)

  def create_iteration(self, task_id: str, spec: dict) -> dict:
    """Request the next iteration of a client-driven task. 409 means nothing changed."""
    return self._json("POST", self._iterations(task_id), spec)

  def iterations(self, task_id: str, start: int = 1, limit: int = 100) -> list:
    """The iteration history, oldest first, from ``start`` (1-based)."""
    query = urllib.parse.urlencode({"from": int(start), "limit": int(limit)})
    return self._json("GET", f"{self._iterations(task_id)}?{query}")

  def iteration(self, task_id: str, number: int) -> dict:
    return self._json("GET", f"{self._iterations(task_id)}/{int(number)}")

  def cancel_iteration(self, task_id: str, number: int) -> dict:
    """Give up on one iteration; the session survives it."""
    return self._json("POST", f"{self._iterations(task_id)}/{int(number)}:cancel")

  @staticmethod
  def _iterations(task_id: str) -> str:
    return "/driver/v1/tasks/" + _segment(task_id) + "/iterations"

  def _json(self, method: str, path: str, body=None, headers: dict | None = None, *, deadline=None):
    deadline = deadline or Deadline()
    payload = None if body is None else json.dumps(body).encode("utf-8")
    for attempt in range(3):
      deadline.remaining()
      try:
        return _parse(
          _fetch(method, self.endpoint + path, payload, self._headers(payload, headers), deadline=deadline)
        )
      except DriverError as error:
        if error.status != 401:
          raise
        if attempt == 2:
          raise _auth.AuthError("The server rejected the refreshed credentials.") from None
        self._token = _auth.bearer(server=self.endpoint, rejected=self._token, deadline=deadline)

  def _headers(self, payload, extra: dict | None = None) -> dict:
    headers = {"Accept": "application/json"}
    if payload is not None:
      headers["Content-Type"] = "application/json"
    if self._token:
      headers["Authorization"] = "Bearer " + self._token
    if extra:
      headers.update(extra)
    return headers


def upload(storage: dict, path: str, upload_uri: str) -> str:
  """PUT the file to its signed URI and return the SHA-256 hex the driver expects."""
  storage = with_override(storage)
  if storage.get("type") == "Fs":
    target = resolve_fs_path(storage, upload_uri)
    os.makedirs(os.path.dirname(target), exist_ok=True)
    shutil.copyfile(path, target)
    return checksum(path)
  url = resolve_uri(storage, upload_uri)
  headers = {"Content-Type": "application/octet-stream", "Content-Length": str(os.path.getsize(path))}
  host = storage.get("hostHeader")
  if host:
    headers["Host"] = host

  def send():
    with open(path, "rb") as body:
      request = urllib.request.Request(url, data=body, headers=headers, method="PUT")
      return _read(request, ARTIFACT_TIMEOUT)

  _with_retry("PUT " + safe_uri(url), send, url=url)
  return checksum(path)


def download(storage: dict, ref: dict, target: str) -> str:
  """GET an artifact reference into ``target``, verifying its checksum when it carries one."""
  storage = with_override(storage)
  if storage.get("type") == "Fs":
    shutil.copyfile(resolve_fs_path(storage, ref["path"]), target)
    return _verify_checksum(ref, target)
  url = resolve_uri(storage, ref["path"])
  headers = {}
  host = storage.get("hostHeader")
  if host:
    headers["Host"] = host

  def fetch():
    request = urllib.request.Request(url, headers=headers, method="GET")
    with _open(request, ARTIFACT_TIMEOUT) as response, open(target, "wb") as sink:
      while True:
        block = response.read(CHUNK)
        if not block:
          break
        sink.write(block)

  _with_retry("GET " + safe_uri(url), fetch, url=url)
  return _verify_checksum(ref, target)


def _verify_checksum(ref: dict, target: str) -> str:
  expected = ref.get("checksum") or ""
  if expected:
    actual = checksum(target)
    if actual != expected:
      raise DriverError(
        f"Checksum mismatch for '{ref['path']}': expected {expected}, got {actual}"
      )
  return target


def resolve_fs_path(storage: dict, uri: str) -> str:
  """`ifed server` hands out plain paths under its work dir (FileStorage.resolveSecure)."""
  root = os.path.realpath(_fs_root(storage))
  resolved = os.path.realpath(os.path.join(root, uri.split("?", 1)[0].lstrip("/")))
  if resolved != root and not resolved.startswith(root + os.sep):
    raise DriverError(
      f"Artifact path '{safe_uri(uri)}' escapes the storage root '{root}'."
    )
  return resolved


def _fs_root(storage: dict) -> str:
  """Jackson writes the Fs rootDir (a java.nio.file.Path) as a file:// URI, not as a plain path."""
  root = storage.get("rootDir")
  if not isinstance(root, str) or not root:
    raise DriverError(f"Fs artifact storage has no usable rootDir: {storage!r}")
  parts = urllib.parse.urlsplit(root)
  if parts.scheme != "file":
    return root
  if parts.netloc not in ("", "localhost"):
    raise DriverError(f"Fs artifact storage root '{root}' is not on this machine.")
  return urllib.request.url2pathname(parts.path)


def with_override(storage: dict) -> dict:
  """IFED_STORAGE_TYPE=http retargets the declared endpoint, keeping the signed host in a Host
  header -- ArtifactStorageSpec.withOverride, so the SDK reaches a docker stack like the CLI does."""
  if os.environ.get("IFED_STORAGE_TYPE") != "http" or storage.get("type") != "Http":
    return storage
  endpoint = os.environ.get("IFED_STORAGE_HTTP_ENDPOINT")
  if not endpoint:
    raise DriverError("IFED_STORAGE_TYPE=http needs IFED_STORAGE_HTTP_ENDPOINT to point at the storage.")
  declared = urllib.parse.urlsplit(storage.get("endpoint", "")).netloc
  return {**storage, "endpoint": endpoint, "hostHeader": storage.get("hostHeader") or declared or None}


def resolve_uri(storage: dict, uri: str) -> str:
  """Signed URIs are relative to the storage endpoint (GcsBucket.makeSignUrl), and pinned to it."""
  base = _endpoint(storage).rstrip("/") + "/"
  resolved = urllib.parse.urljoin(base, uri.lstrip("/"))
  base_parts = urllib.parse.urlsplit(base)
  parts = urllib.parse.urlsplit(resolved)
  if (parts.scheme, parts.netloc) != (base_parts.scheme, base_parts.netloc):
    raise DriverError(
      f"Artifact URI '{safe_uri(uri)}' resolves outside the storage endpoint "
      f"'{safe_uri(base)}': the client transfers artifacts only to and from the storage the "
      f"driver declared."
    )
  # urljoin has already collapsed any '..', so containment is what is left to check.
  if not parts.path.startswith(base_parts.path):
    raise DriverError(
      f"Artifact URI '{safe_uri(uri)}' escapes the storage endpoint path '{base_parts.path}'."
    )
  return resolved


def checksum(path: str) -> str:
  """SHA-256 hex, computed client-side exactly as ChecksumAwareStorage does."""
  digest = hashlib.sha256()
  with open(path, "rb") as handle:
    for block in iter(lambda: handle.read(CHUNK), b""):
      digest.update(block)
  return digest.hexdigest()


def safe_uri(uri: str) -> str:
  """Never let a signature token reach a log line or a traceback."""
  return uri.split("?", 1)[0]


def _endpoint(storage: dict) -> str:
  kind = storage.get("type")
  if kind != "Http":
    raise DriverError(
      f"Unsupported artifact storage '{kind}': the Python client speaks Http (a remote driver) "
      f"and Fs (a local `ifed server`). Run the task with the ifed CLI instead."
    )
  return storage["endpoint"]


def _segment(value: str) -> str:
  return urllib.parse.quote(value, safe="")


def _authority(url: str) -> tuple:
  parts = urllib.parse.urlsplit(url)
  return parts.scheme, parts.netloc


def _drop_authorization(request) -> None:
  # urllib keeps two header dicts and capitalizes the keys it stores.
  for store in (request.headers, request.unredirected_hdrs):
    for name in [key for key in store if key.lower() == "authorization"]:
      del store[name]


def _fetch(method: str, url: str, payload, headers: dict, *, deadline=None) -> bytes:
  deadline = deadline or Deadline()
  request = urllib.request.Request(url, data=payload, headers=headers, method=method)
  return _with_retry(
    f"{method} {safe_uri(url)}",
    lambda: deadline.call(lambda: _read(request, deadline.remaining(JSON_TIMEOUT), deadline=deadline)),
    deadline=deadline, url=url,
  )


def _read(request, timeout, *, deadline=None) -> bytes:
  with _open(request, timeout, deadline=deadline) as response:
    return (deadline or Deadline()).read(response)


def _open(request, timeout, *, deadline=None):
  # urllib's HTTPError is a URLError subclass, so make the status explicit before retry sees it.
  try:
    return _OPENER.open(request, timeout=timeout)
  except urllib.error.HTTPError as error:
    with error:
      body = (deadline or Deadline()).read(error).decode("utf-8", "replace")
    raise DriverError(
      f"{request.get_method()} {safe_uri(request.full_url)} failed: HTTP {error.code} {body[:500]}",
      status=error.code,
      body=body,
      url=request.full_url,
    ) from error


def _with_retry(what: str, call, *, deadline=None, url=None):
  deadline = deadline or Deadline()
  for attempt in range(1, MAX_ATTEMPTS + 1):
    deadline.remaining()
    try:
      result = call()
      deadline.remaining()
      return result
    except DeadlineExceeded:
      raise
    except DriverError as error:
      if error.url is None:
        error.url = url
      if attempt == MAX_ATTEMPTS or error.status not in RETRIABLE_STATUSES:
        raise
    except _TRANSIENT as error:
      if attempt == MAX_ATTEMPTS:
        raise DriverError(f"{what} failed after {MAX_ATTEMPTS} attempts: {error}", url=url) from error
    _backoff(attempt, deadline=deadline)


def _backoff(attempt: int, *, deadline=None) -> None:
  delay = min(BASE_BACKOFF_MS << (attempt - 1), MAX_BACKOFF_MS) + random.randint(0, 250)
  (deadline or Deadline()).sleep(delay / 1000.0)


def _parse(payload: bytes):
  if not payload.strip():
    return {}
  return json.loads(payload.decode("utf-8"))
