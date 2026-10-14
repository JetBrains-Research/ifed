"""Noninteractive authentication from the shared CLI credential cache."""

import json
import hashlib
import os
import re
import stat
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone

from ifed.errors import DriverError
from ifed.remote._deadline import Deadline

TOKEN_URL = "https://oauth2.googleapis.com/token"

_INSTANT = re.compile(
  r"^(\d{4}-\d{2}-\d{2})[Tt ](\d{2}:\d{2}(?::\d{2})?)(?:\.(\d+))?(Z|z|[+-]\d{2}:?\d{2})?$"
)


class AuthError(DriverError):
  """Authentication could not be completed without user action."""

  def __init__(self, message):
    super().__init__(
      message + " The Python SDK does not support interactive login. "
      "Run 'ifed login --server <URL>' in a terminal and sign in with an authorized "
      "Google account. The SDK automatically reuses the CLI credential cache.",
      status=401,
    )


class AuthRejected(AuthError):
  """The token endpoint refused the credentials; only a fresh login recovers."""


def credentials_path(server: str) -> str:
  """The cache the Kotlin CLI writes, so one login serves both clients."""
  root = os.path.join(os.path.expanduser("~"), ".ifed")
  digest = hashlib.sha256(server.rstrip("/").encode("utf-8")).hexdigest()
  return os.path.join(root, "credentials", digest + ".json")


def bearer(*, server: str, rejected=None, deadline=None) -> str:
  """Reuse or refresh CLI credentials without prompting."""
  deadline = deadline or Deadline()
  deadline.remaining()
  cached = load(server)
  if cached and cached["id_token"] != rejected and not is_expired(cached):
    return cached["id_token"]
  if cached and cached.get("refresh_token"):
    try:
      refreshed = _refresh(cached, deadline=deadline)
    except AuthRejected:
      raise AuthError("The cached refresh token was rejected.") from None
    if refreshed["id_token"] == rejected:
      raise AuthError("Refreshing credentials did not replace the rejected ID token.")
    return save(refreshed, server)["id_token"]
  raise AuthError("No usable credentials are available.")


def load(server: str):
  """The cached credentials, or ``None``; a malformed file counts as absent."""
  path = credentials_path(server)
  try:
    with open(path, encoding="utf-8") as handle:
      cached = json.load(handle)
    if not isinstance(cached, dict):
      return None
    for key in ("client_id", "client_secret", "id_token"):
      if not isinstance(cached.get(key), str) or not cached[key].strip():
        return None
    if not isinstance(cached.get("expiry"), str):
      return None
    parse_instant(cached["expiry"])
    return cached
  except (OSError, ValueError):
    return None


def save(credentials: dict, server: str) -> dict:
  """Write the shared CLI credential format, owner-only."""
  path = credentials_path(server)
  os.makedirs(os.path.dirname(path), exist_ok=True)
  body = {
    "client_id": credentials["client_id"],
    "client_secret": credentials["client_secret"],
    "access_token": credentials["access_token"],
    "refresh_token": credentials.get("refresh_token"),
    "id_token": credentials["id_token"],
    "expiry": credentials["expiry"],
  }
  flags = os.O_WRONLY | os.O_CREAT | os.O_TRUNC | os.O_NOFOLLOW
  with os.fdopen(os.open(path, flags, 0o600), "w", encoding="utf-8") as handle:
    json.dump(body, handle)
  # An already-existing file keeps its own mode, so tighten it too.
  os.chmod(path, stat.S_IRUSR | stat.S_IWUSR)
  return body


def is_expired(credentials: dict) -> bool:
  """True once the cached expiry is in the past."""
  return datetime.now(timezone.utc) > parse_instant(credentials["expiry"])


def parse_instant(text: str) -> datetime:
  """Accept the ISO-8601 forms Jackson emits: trailing ``Z``, an offset, any fraction width."""
  match = _INSTANT.match(text.strip())
  if not match:
    raise ValueError(f"Unrecognized instant: {text}")
  date, clock, fraction, offset = match.groups()
  if len(clock) == 5:
    clock = clock + ":00"
  micros = (fraction or "0")[:6].ljust(6, "0")
  if offset is None or offset in ("Z", "z"):
    zone = "+00:00"
  else:
    zone = offset if ":" in offset else offset[:3] + ":" + offset[3:]
  return datetime.fromisoformat(date + "T" + clock + "." + micros + zone)


def format_instant(moment: datetime) -> str:
  return moment.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ")


def _refresh(cached: dict, *, deadline=None) -> dict:
  response = _post(TOKEN_URL, {
    "client_id": cached["client_id"],
    "client_secret": cached["client_secret"],
    "refresh_token": cached["refresh_token"],
    "grant_type": "refresh_token",
  }, deadline=deadline)
  return _credentials(response, cached)


def _credentials(response: dict, previous: dict) -> dict:
  id_token = response.get("id_token")
  if not id_token:
    raise AuthError("Token response carried no id_token")
  expires_in = float(response.get("expires_in") or 3600)
  return {
    "client_id": previous["client_id"],
    "client_secret": previous["client_secret"],
    "access_token": response.get("access_token") or previous.get("access_token") or "",
    "refresh_token": response.get("refresh_token") or previous.get("refresh_token"),
    "id_token": id_token,
    "expiry": format_instant(datetime.now(timezone.utc) + timedelta(seconds=expires_in)),
  }


def _post(url: str, form: dict, *, deadline=None) -> dict:
  deadline = deadline or Deadline()
  data = urllib.parse.urlencode(form).encode("utf-8")
  request = urllib.request.Request(
    url, data=data, headers={"Content-Type": "application/x-www-form-urlencoded"}
  )

  def send():
    try:
      with urllib.request.urlopen(request, timeout=deadline.remaining(30)) as response:
        return json.loads(deadline.read(response).decode("utf-8"))
    except urllib.error.HTTPError as error:
      error.close()
      error_type = AuthRejected if error.code in (400, 401) else AuthError
      raise error_type(f"Token refresh failed: HTTP {error.code}.") from None

  return deadline.call(send)
