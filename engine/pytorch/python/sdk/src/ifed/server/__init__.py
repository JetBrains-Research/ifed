"""Server-only metrics publishing. No torch/trackio dependency. No file I/O."""
from __future__ import annotations

import math
import numbers
from typing import TYPE_CHECKING

if TYPE_CHECKING:
  from ifed.metrics import MetricsBundle

_SCHEMA = 1

# cap accumulated metric keys, mirroring the meter Constants
MAX_METRIC_KEYS = 10_000

# cap metric key length to bound sink disk usage
MAX_KEY_LEN = 256

# printable-ASCII key allowlist, mirroring the meter's ValidatingMetricsParser.checkKeyShape
_KEY_EXTRA = set(" ._/:@()%+-[]")


def _check_key(key, kind: str) -> None:
  if not isinstance(key, str):
    raise ValueError(f"{kind} {key!r} is not a string")
  if len(key) > MAX_KEY_LEN:
    raise ValueError(f"{kind} length {len(key)} exceeds cap {MAX_KEY_LEN}")
  for ch in key:
    if not ("a" <= ch <= "z" or "A" <= ch <= "Z" or "0" <= ch <= "9" or ch in _KEY_EXTRA):
      raise ValueError(f"{kind} {key!r} has a disallowed character {ch!r} (allowed: A-Za-z0-9 space . _ / : @ ( ) % + - [ ])")

# cap total histogram elements, mirroring the meter Constants
MAX_HISTOGRAM_ELEMENTS = 1_000_000

# this module travels inside the plan bundle, so a module global would be a per-copy
# fork; the channel lives in ifed_server_abi, which always travels by reference
_NS = "ifed.metrics/1"


def _section():
  # imported in-body: a module-scope binding would be captured by value with this module
  import ifed_server_abi

  channel = ifed_server_abi.channel()
  if channel is None:
    return None
  section = channel.get(_NS)
  if section is None:
    section = {"scalars": {}, "histograms": {}, "edges": {}}
    channel[_NS] = section
  return section


def _envelope_of(channel) -> dict:
  section = (channel or {}).get(_NS) or {}
  envelope = {
    "schema": _SCHEMA,
    "scalars": dict(section.get("scalars", {})),
    "histograms": dict(section.get("histograms", {})),
  }
  # optional section: absent when no producer emitted edges (keeps the wire minimal)
  edges = section.get("edges")
  if edges:
    envelope["histogram_edges"] = dict(edges)
  return envelope


def _begin() -> None:
  import ifed_server_abi

  ifed_server_abi.open_channel()


def _end() -> dict:
  import ifed_server_abi

  return _envelope_of(ifed_server_abi.close_channel())


def _validate_scalars(scalars) -> dict[str, float]:
  validated: dict[str, float] = {}
  for key, value in scalars.items():
    _check_key(key, "metric key")
    if isinstance(value, bool) or not isinstance(value, numbers.Real) or not math.isfinite(value):
      raise ValueError(f"metric {key!r} is not a finite number: {value!r}")
    validated[key] = float(value)
  return validated


def _validate_histograms(histograms) -> dict[str, list[float]]:
  validated: dict[str, list[float]] = {}
  for key, values in histograms.items():
    _check_key(key, "histogram key")
    if not isinstance(values, list):
      raise ValueError(f"histogram {key!r} is not a list: {values!r}")
    out: list[float] = []
    for element in values:
      if isinstance(element, bool) or not isinstance(element, numbers.Real) or not math.isfinite(element):
        raise ValueError(f"histogram {key!r} has a non-finite element: {element!r}")
      out.append(float(element))
    validated[key] = out
  return validated


def _validate_histogram_edges(edges, histograms) -> dict[str, list[float]]:
  validated: dict[str, list[float]] = {}
  for key, values in edges.items():
    _check_key(key, "histogram edges key")
    if not isinstance(values, list):
      raise ValueError(f"histogram edges {key!r} is not a list: {values!r}")
    counts = histograms.get(key)
    if counts is None:
      raise ValueError(f"histogram edges {key!r} has no matching histogram")
    if len(values) != len(counts) + 1:
      raise ValueError(f"histogram edges {key!r} must have {len(counts) + 1} entries, got {len(values)}")
    out: list[float] = []
    for element in values:
      if isinstance(element, bool) or not isinstance(element, numbers.Real) or not math.isfinite(element):
        raise ValueError(f"histogram edges {key!r} has a non-finite element: {element!r}")
      out.append(float(element))
    for i in range(len(out) - 1):
      if out[i + 1] <= out[i]:
        raise ValueError(f"histogram edges {key!r} must be strictly increasing")
    validated[key] = out
  return validated


def push_metrics(bundle: "MetricsBundle") -> None:
  section = _section()
  if section is None:
    return
  acc_scalars, acc_hist, acc_edges = section["scalars"], section["histograms"], section["edges"]
  scalars = _validate_scalars(bundle.scalars)
  histograms = _validate_histograms(bundle.histograms)
  edges = _validate_histogram_edges(bundle.histogram_edges or {}, {**acc_hist, **histograms})
  if len(acc_scalars.keys() | acc_hist.keys() | scalars.keys() | histograms.keys()) > MAX_METRIC_KEYS:
    raise ValueError(f"metric key count exceeds cap {MAX_METRIC_KEYS}")
  merged_hist = {**acc_hist, **histograms}
  merged_edges = {**acc_edges, **edges}
  total_elements = sum(len(v) for v in merged_hist.values()) + sum(len(v) for v in merged_edges.values())
  if total_elements > MAX_HISTOGRAM_ELEMENTS:
    raise ValueError(f"histogram element count exceeds cap {MAX_HISTOGRAM_ELEMENTS}")
  acc_scalars.update(scalars)
  acc_hist.update(histograms)
  acc_edges.update(edges)
