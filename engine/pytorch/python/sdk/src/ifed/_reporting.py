"""SDK -> `ifed run` reporting channel (client side).

When wrapped by ``ifed run``, the runner injects ``IFED_RUN_REPORT`` (``host:port``
of a loopback capability socket), ``IFED_RUN_TOKEN`` (a one-time secret), and
``IFED_RUN_ACTIVE=1``. The SDK connects once, authenticates, negotiates a protocol
version, and reports mandatory task-lifecycle events (each acknowledged) plus
optional bounded metrics. Absent those env vars, :func:`active_reporter` returns
``None`` and every call is a no-op.

Frames: a 4-byte big-endian length prefix + UTF-8 JSON, max 64 KiB. Each event
carries a monotonic ``seq`` and a UUID ``eventId``; mandatory events block for an
``ack``/``nack`` keyed by ``eventId`` (the runner replays acks for duplicate ids).
"""

import json
import os
import socket
import struct
import threading
import uuid
from collections import deque
from typing import Any, Dict, Optional, Tuple

from ifed.errors import ReporterUnavailableError

PROTOCOL_VERSION: Tuple[int, int] = (1, 0)
MAX_FRAME_BYTES = 64 * 1024
MAX_METRIC_BYTES = 8 * 1024
METRIC_QUEUE_MAX = 100
ACK_MANDATORY = frozenset({
  "task-create-intent", "task-created", "round-submitted", "round-ready",
  "task-completed", "task-cancelled",
})


def _write_frame(sock: socket.socket, obj: Dict[str, Any]) -> None:
  raw = json.dumps(obj, separators=(",", ":")).encode("utf-8")
  if len(raw) > MAX_FRAME_BYTES:
    raise ReporterUnavailableError(f"reporting frame exceeds {MAX_FRAME_BYTES} bytes")
  sock.sendall(struct.pack(">I", len(raw)) + raw)


def _read_frame(sock: socket.socket) -> Dict[str, Any]:
  header = _recv_exact(sock, 4)
  (length,) = struct.unpack(">I", header)
  if length > MAX_FRAME_BYTES:
    raise ReporterUnavailableError(f"reporting frame exceeds {MAX_FRAME_BYTES} bytes")
  body = _recv_exact(sock, length)
  return json.loads(body.decode("utf-8"))


def _recv_exact(sock: socket.socket, n: int) -> bytes:
  chunks = []
  remaining = n
  while remaining > 0:
    chunk = sock.recv(remaining)
    if not chunk:
      raise ReporterUnavailableError("reporting channel closed")
    chunks.append(chunk)
    remaining -= len(chunk)
  return b"".join(chunks)


class Reporter:
  """A connected reporting capability. Not thread-safe across ``send_event`` calls;
  the SDK drives it from the single task-management thread."""

  def __init__(self, host: str, port: int, token: str, *, timeout: float = 30.0):
    self._endpoint: Optional[str] = None
    self._seq = 0
    self._lock = threading.Lock()
    self._closed = False
    try:
      self._sock = socket.create_connection((host, port), timeout=timeout)
      self._sock.settimeout(timeout)
      _write_frame(self._sock, {
        "type": "hello", "version": list(PROTOCOL_VERSION), "token": token, "pid": os.getpid(),
      })
      ack = _read_frame(self._sock)
    except (OSError, ReporterUnavailableError) as e:
      raise ReporterUnavailableError(f"could not connect to the ifed run reporter: {e}") from None
    if ack.get("type") != "hello-ack":
      raise ReporterUnavailableError(f"reporter handshake failed: {ack!r}")
    server_major = (ack.get("version") or [0])[0]
    if server_major != PROTOCOL_VERSION[0]:
      raise ReporterUnavailableError(
        f"reporting protocol version mismatch: client {PROTOCOL_VERSION[0]}, server {server_major}"
      )
    # Bounded, drop-oldest metric queue drained by a background sender (unacked).
    self._metrics: deque = deque(maxlen=METRIC_QUEUE_MAX)
    self._metric_wake = threading.Event()
    self._metric_thread = threading.Thread(target=self._drain_metrics, daemon=True)
    self._metric_thread.start()

  def set_endpoint(self, endpoint: str) -> None:
    """Record the client's normalized target so intent events can carry it."""
    self._endpoint = endpoint

  def send_event(self, event_type: str, payload: Optional[Dict[str, Any]] = None,
                 *, event_id: Optional[str] = None, operation_id: Optional[str] = None) -> Dict[str, Any]:
    """Send a mandatory lifecycle event and block for its ack. ``event_id`` may be
    reused across retries so the runner replays the original ack."""
    if self._closed:
      raise ReporterUnavailableError("reporter is closed")
    frame: Dict[str, Any] = dict(payload or {})
    frame["type"] = event_type
    frame["eventId"] = event_id or uuid.uuid4().hex
    if operation_id is not None:
      frame["operationId"] = operation_id
    with self._lock:
      self._seq += 1
      frame["seq"] = self._seq
      try:
        _write_frame(self._sock, frame)
        ack = _read_frame(self._sock)
      except (OSError, ReporterUnavailableError) as e:
        raise ReporterUnavailableError(f"reporting event {event_type} failed: {e}") from None
    if ack.get("eventId") != frame["eventId"]:
      raise ReporterUnavailableError(f"reporter ack mismatch for {event_type}: {ack!r}")
    if ack.get("type") not in ("ack", "nack"):
      raise ReporterUnavailableError(f"unexpected reporter reply for {event_type}: {ack!r}")
    # A nack is returned (not raised) so the caller can map specific reasons
    # (e.g. endpoint-mismatch -> ConfigurationError).
    return ack

  def metric(self, payload: Dict[str, Any]) -> bool:
    """Queue an optional metric (unacked, drop-oldest under pressure). Returns
    True if accepted into the queue, False if the reporter is closed or the
    metric is oversized."""
    if self._closed:
      return False
    try:
      raw = json.dumps(payload, separators=(",", ":")).encode("utf-8")
    except (TypeError, ValueError):
      return False
    if len(raw) > MAX_METRIC_BYTES:
      return False
    self._metrics.append(payload)  # deque(maxlen) drops the oldest under pressure
    self._metric_wake.set()
    return True

  def _drain_metrics(self) -> None:
    while not self._closed:
      self._metric_wake.wait(timeout=1.0)
      self._metric_wake.clear()
      while self._metrics and not self._closed:
        try:
          payload = self._metrics.popleft()
        except IndexError:
          break
        frame = dict(payload)
        frame["type"] = "metric"
        with self._lock:
          try:
            _write_frame(self._sock, frame)
          except (OSError, ReporterUnavailableError):
            return  # sender is dead; stop silently (metrics are best-effort)

  def close(self) -> None:
    self._closed = True
    self._metric_wake.set()
    try:
      self._sock.close()
    except OSError:
      pass


_active: Optional[Reporter] = None
_active_lock = threading.Lock()
_probed = False


def active_reporter() -> Optional[Reporter]:
  """The process-wide reporter if running under ``ifed run``, else None. Connects
  lazily on first call; a failed connect raises :class:`ReporterUnavailableError`."""
  global _active, _probed
  with _active_lock:
    if _probed:
      return _active
    _probed = True
    target = os.environ.get("IFED_RUN_REPORT")
    token = os.environ.get("IFED_RUN_TOKEN")
    if not target or not token:
      _active = None
      return None
    host, _, port = target.rpartition(":")
    _active = Reporter(host or "127.0.0.1", int(port), token)
    return _active


def reset_active_reporter_for_tests() -> None:
  """Test hook: forget the cached reporter so env changes take effect."""
  global _active, _probed
  with _active_lock:
    if _active is not None:
      _active.close()
    _active = None
    _probed = False
