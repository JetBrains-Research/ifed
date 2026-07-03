"""Minimal stdlib HTTP layer for the driver + artifact-storage endpoints."""

import hashlib
import json
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path


class DriverError(RuntimeError):
  """A driver or artifact-storage HTTP call failed."""


def sha256_file(path) -> str:
  digest = hashlib.sha256()
  with open(path, "rb") as f:
    for chunk in iter(lambda: f.read(1 << 20), b""):
      digest.update(chunk)
  return digest.hexdigest()


class DriverHttp:
  def __init__(self, endpoint: str, token=None, timeout=120):
    self.endpoint = endpoint.rstrip("/")
    self.token = token
    self.timeout = timeout

  def _request(self, method, url, data=None, content_type=None):
    headers = {}
    if self.token:
      headers["Authorization"] = f"Bearer {self.token}"
    if content_type:
      headers["Content-Type"] = content_type
    req = urllib.request.Request(url, data=data, method=method, headers=headers)
    try:
      with urllib.request.urlopen(req, timeout=self.timeout) as resp:
        return resp.read()
    except urllib.error.HTTPError as e:
      body = e.read().decode("utf-8", "replace")
      raise DriverError(f"{method} {url.split('?')[0]} returned {e.code}: {body}") from None
    except urllib.error.URLError as e:
      raise DriverError(f"{method} {url.split('?')[0]} failed: {e.reason}") from None

  def json(self, method, path, body=None):
    data = json.dumps(body).encode() if body is not None else None
    raw = self._request(
      method, f"{self.endpoint}{path}", data, "application/json" if data else None
    )
    return json.loads(raw) if raw else None

  def get_uploads(self, targets):
    query = urllib.parse.urlencode([("target", t) for t in targets])
    return self.json("GET", f"/driver/v1/uploads?{query}")

  # -- artifact storage ------------------------------------------------------

  @staticmethod
  def _resolve(storage, path_or_url):
    """GCS signed URLs come back absolute; the Http backend hands out paths
    relative to its endpoint."""
    if path_or_url.startswith(("http://", "https://")):
      return path_or_url
    if storage.get("type") != "Http":
      raise DriverError(
        f"cannot access {storage.get('type')} artifact storage from ifed_client; "
        "configure the driver with Http or Gcs (signed URL) storage"
      )
    endpoint = storage["endpoint"].rstrip("/")
    return f"{endpoint}/{path_or_url.lstrip('/')}"

  def upload_file(self, storage, upload_uri, local_path):
    url = self._resolve(storage, upload_uri)
    with open(local_path, "rb") as f:
      data = f.read()
    self._request("PUT", url, data, "application/octet-stream")

  def download_file(self, storage, path, checksum, local_path):
    url = self._resolve(storage, path)
    raw = self._request("GET", url)
    if checksum:
      actual = hashlib.sha256(raw).hexdigest()
      if actual != checksum:
        raise DriverError(f"checksum mismatch for {path}: expected {checksum}, got {actual}")
    Path(local_path).write_bytes(raw)
