"""Google device flow against ``~/.ifed/credentials.json``, shared with the `ifed` CLI."""

import html
import json
import os
import re
import stat
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from datetime import datetime, timedelta, timezone

from ifed.remote._deadline import Deadline

# Installed-application credentials: semi-public by design, copied from the Kotlin CLI.
CLIENT_ID = "291466669625-n7tsou4n40g5leqri9krc8av2d6oqhg3.apps.googleusercontent.com"
CLIENT_SECRET = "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"

DEVICE_CODE_URL = "https://oauth2.googleapis.com/device/code"
TOKEN_URL = "https://oauth2.googleapis.com/token"
SCOPE = "openid email profile"
DEVICE_CODE_GRANT = "urn:ietf:params:oauth:grant-type:device_code"

_INSTANT = re.compile(
  r"^(\d{4}-\d{2}-\d{2})[Tt ](\d{2}:\d{2}(?::\d{2})?)(?:\.(\d+))?(Z|z|[+-]\d{2}:?\d{2})?$"
)


class AuthError(RuntimeError):
  """Authentication could not be completed."""


class AuthRejected(AuthError):
  """The token endpoint refused the credentials; only a fresh login recovers."""


def credentials_path() -> str:
  """The cache the Kotlin CLI writes, so one login serves both clients."""
  return os.path.join(os.path.expanduser("~"), ".ifed", "credentials.json")


def bearer(*, deadline=None) -> str:
  """The id_token to send as ``Authorization: Bearer`` — oauth2-proxy checks OIDC, not access."""
  deadline = deadline or Deadline()
  deadline.remaining()
  cached = load()
  if cached and not is_expired(cached):
    return cached["id_token"]
  if cached and cached.get("refresh_token"):
    try:
      return save(_refresh(cached, deadline=deadline))["id_token"]
    except AuthRejected:
      pass  # the grant is gone; anything else (network, server fault) must not become a prompt
  return force_bearer(deadline=deadline)


def force_bearer(*, deadline=None) -> str:
  """Run the device flow unconditionally and replace the cache."""
  return save(_device_flow(deadline=deadline))["id_token"]


def load():
  """The cached credentials, or ``None``; a malformed file counts as absent."""
  try:
    with open(credentials_path(), encoding="utf-8") as handle:
      cached = json.load(handle)
    if not isinstance(cached, dict):
      return None
    if not cached.get("id_token") or not cached.get("expiry"):
      return None
    parse_instant(cached["expiry"])
    return cached
  except (OSError, ValueError):
    return None


def save(credentials: dict) -> dict:
  """Write the four snake_case keys the CLI expects, owner-only."""
  path = credentials_path()
  os.makedirs(os.path.dirname(path), exist_ok=True)
  body = {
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


def _device_flow(*, deadline=None) -> dict:
  deadline = deadline or Deadline()
  started = _post(DEVICE_CODE_URL, {"client_id": CLIENT_ID, "scope": SCOPE}, deadline=deadline)
  url = started.get("verification_url") or started.get("verification_uri")
  print(f"Authentication required, visit: {url}")
  print(f"And enter code: {started['user_code']}")
  _show_link(url)
  interval = float(started.get("interval") or 5)
  expires = time.monotonic() + float(started.get("expires_in") or 1800)
  sys.stdout.write("Waiting for authentication")
  sys.stdout.flush()
  while time.monotonic() < expires:
    deadline.sleep(min(interval, max(0, expires - time.monotonic())))
    if time.monotonic() >= expires:
      break
    sys.stdout.write(".")
    sys.stdout.flush()
    response = _post(TOKEN_URL, {
      "client_id": CLIENT_ID,
      "client_secret": CLIENT_SECRET,
      "device_code": started["device_code"],
      "grant_type": DEVICE_CODE_GRANT,
    }, raise_on_error=False, deadline=deadline)
    error = response.get("error")
    if error == "authorization_pending":
      continue
    if error == "slow_down":
      interval += 5
      continue
    if error:
      raise AuthError(f"{error} - {response.get('error_description') or 'No details'}")
    print(" done!")
    print("Authentication successful!")
    return _credentials(response)
  raise AuthError("Authentication timed out. Please try again.")


def _refresh(cached: dict, *, deadline=None) -> dict:
  response = _post(TOKEN_URL, {
    "client_id": CLIENT_ID,
    "client_secret": CLIENT_SECRET,
    "refresh_token": cached["refresh_token"],
    "grant_type": "refresh_token",
  }, deadline=deadline)
  return _credentials(response, cached)


def _credentials(response: dict, previous=None) -> dict:
  previous = previous or {}
  id_token = response.get("id_token") or previous.get("id_token")
  if not id_token:
    raise AuthError("Token response carried no id_token")
  expires_in = float(response.get("expires_in") or 3600)
  return {
    "access_token": response.get("access_token") or previous.get("access_token") or "",
    "refresh_token": response.get("refresh_token") or previous.get("refresh_token"),
    "id_token": id_token,
    "expiry": format_instant(datetime.now(timezone.utc) + timedelta(seconds=expires_in)),
  }


def _post(url: str, form: dict, raise_on_error: bool = True, *, deadline=None) -> dict:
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
      with error:
        body = deadline.read(error).decode("utf-8", "replace")
      try:
        parsed = json.loads(body)
      except ValueError:
        raise AuthError(f"{url} failed: HTTP {error.code} {body[:200]}") from error
      if raise_on_error and parsed.get("error"):
        raise AuthRejected(
          f"{parsed['error']} - {parsed.get('error_description') or 'No details'}"
        ) from error
      return parsed

  return deadline.call(send)


def _show_link(url: str) -> None:
  if not url or not _is_web_url(url):
    return
  try:
    from IPython.display import HTML, display
    escaped = html.escape(url, quote=True)
    display(HTML(f'<a href="{escaped}" target="_blank" rel="noopener">{escaped}</a>'))
  except Exception:
    pass


def _is_web_url(url: str) -> bool:
  """Only http(s) becomes a clickable link: a javascript:/data: href executes on click."""
  try:
    return urllib.parse.urlsplit(url).scheme.lower() in ("http", "https")
  except ValueError:
    return False
