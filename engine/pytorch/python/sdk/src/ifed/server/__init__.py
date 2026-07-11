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

_ACTIVE = False
_ACC_SCALARS: dict[str, float] = {}
_ACC_HIST: dict[str, list[float]] = {}
_ACC_EDGES: dict[str, list[float]] = {}


def _begin() -> None:
  global _ACTIVE, _ACC_SCALARS, _ACC_HIST, _ACC_EDGES
  _ACTIVE = True
  _ACC_SCALARS = {}
  _ACC_HIST = {}
  _ACC_EDGES = {}


def _end() -> dict:
  global _ACTIVE, _ACC_SCALARS, _ACC_HIST, _ACC_EDGES
  envelope = {
    "schema": _SCHEMA,
    "scalars": dict(_ACC_SCALARS),
    "histograms": dict(_ACC_HIST),
  }
  # optional section: absent when no producer emitted edges (keeps the wire minimal)
  if _ACC_EDGES:
    envelope["histogram_edges"] = dict(_ACC_EDGES)
  _ACTIVE = False
  _ACC_SCALARS = {}
  _ACC_HIST = {}
  _ACC_EDGES = {}
  return envelope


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
  if not _ACTIVE:
    return
  scalars = _validate_scalars(bundle.scalars)
  histograms = _validate_histograms(bundle.histograms)
  edges = _validate_histogram_edges(bundle.histogram_edges or {}, {**_ACC_HIST, **histograms})
  if len(_ACC_SCALARS.keys() | _ACC_HIST.keys() | scalars.keys() | histograms.keys()) > MAX_METRIC_KEYS:
    raise ValueError(f"metric key count exceeds cap {MAX_METRIC_KEYS}")
  merged_hist = {**_ACC_HIST, **histograms}
  merged_edges = {**_ACC_EDGES, **edges}
  total_elements = sum(len(v) for v in merged_hist.values()) + sum(len(v) for v in merged_edges.values())
  if total_elements > MAX_HISTOGRAM_ELEMENTS:
    raise ValueError(f"histogram element count exceeds cap {MAX_HISTOGRAM_ELEMENTS}")
  _ACC_SCALARS.update(scalars)
  _ACC_HIST.update(histograms)
  _ACC_EDGES.update(edges)
