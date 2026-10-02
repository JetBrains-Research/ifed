"""Public execution warning presentation."""

from ._failures import _field_label, safe_context

_MESSAGES = {
  "MPS_PRECISION_REDUCED": "float64 was converted to float32 for MPS. Select CPU or restrict GPU execution to CUDA to preserve float64 precision.",
  "DIAGNOSTICS_TRUNCATED": "Additional warning details were omitted. Reduce the number of fields requiring precision conversion to see every warning.",
}


def warning_counts(reports):
  counts = {}
  for report in reports or []:
    if not isinstance(report, dict):
      continue
    warning = report.get("warning") or {}
    if not isinstance(warning, dict):
      continue
    reason = warning.get("reason")
    count = report.get("count", 0)
    if reason not in _MESSAGES or type(count) is not int or count <= 0:
      continue
    field = warning.get("field")
    safe = safe_context({"fields": [{"field": field}]}) if field else None
    label = (_field_label(safe["fields"][0]["field"]) + ": ") if safe else ""
    message = label + _MESSAGES[reason]
    counts[message] = counts.get(message, 0) + count
  return counts
