"""Endpoint identity normalization, mirrored by the Kotlin EndpointIdentity.

Two endpoints are the *same target* when their normal forms are equal. Rules:
lowercase scheme + host, drop the default port for the scheme, drop a trailing
root slash, keep a non-root base path, and preserve credentials. localhost and
127.0.0.1 are deliberately NOT equated (a conflict detector, not a resolver).
"""

from urllib.parse import urlsplit, urlunsplit

_DEFAULT_PORTS = {"http": 80, "https": 443, "ws": 80, "wss": 443}


def normalize_endpoint(url: str) -> str:
  """Return the canonical form of an endpoint URL."""
  if not isinstance(url, str) or not url.strip():
    raise ValueError("endpoint must be a non-empty URL")
  parts = urlsplit(url.strip())
  if not parts.scheme or not parts.hostname:
    raise ValueError(f"endpoint must be an absolute URL with scheme and host: {url!r}")

  scheme = parts.scheme.lower()
  host = parts.hostname.lower()

  # Preserve credentials verbatim (only the host is case-normalized).
  userinfo = ""
  if parts.username is not None:
    userinfo = parts.username
    if parts.password is not None:
      userinfo += f":{parts.password}"
    userinfo += "@"

  # Drop the default port for the scheme; keep any explicit non-default port.
  port = parts.port
  hostport = host
  if port is not None and port != _DEFAULT_PORTS.get(scheme):
    hostport = f"{host}:{port}"

  # Keep a non-root base path; strip a single trailing root slash.
  path = parts.path
  if path == "/":
    path = ""
  elif path.endswith("/"):
    path = path.rstrip("/")

  return urlunsplit((scheme, f"{userinfo}{hostport}", path, "", ""))


def endpoints_conflict(a: str, b: str) -> bool:
  """True when two endpoints normalize to different targets."""
  return normalize_endpoint(a) != normalize_endpoint(b)
