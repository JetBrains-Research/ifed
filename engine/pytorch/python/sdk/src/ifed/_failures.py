"""Closed, privacy-safe agent failure catalog; checked against the JVM catalog in tests."""

import json
import re

REASONS = {
  'ARTIFACT_CONNECTION_FAILED': ('Communication with artifact storage failed.', ''),
  'ARTIFACT_TIMEOUT': ('The artifact transfer timed out.', ''),
  'ARTIFACT_ACCESS_DENIED': ('Artifact storage denied access.', ''),
  'ARTIFACT_NOT_FOUND': ('The artifact was not found in storage.', ''),
  'ARTIFACT_STORAGE_UNAVAILABLE': ('Artifact storage was unavailable.', ''),
  'ARTIFACT_RATE_LIMITED': ('Artifact storage limited the request rate.', ''),
  'ARTIFACT_CHECKSUM_MISMATCH': ('The artifact checksum did not match.', ''),
  'ARTIFACT_LOCAL_IO_FAILED': ('A local artifact file could not be read or written.', ''),
  'ARTIFACT_TRANSFER_FAILED': ('The artifact transfer failed for an unclassified reason.', ''),
  'UNKNOWN': ('The failure cause is unknown.', 'Inspect local agent diagnostics.'),
  'MODEL_CONTRACT_INVALID': ('The model is missing a required execution method.', 'Recompile the plan with a compatible SDK.'),
  'MPS_DTYPE_UNSUPPORTED': ('A tensor dtype is unsupported on MPS.', ''),
  'GPU_UNAVAILABLE': ('The required GPU backend is unavailable.', ''),
  'INVALID_CONFIGURATION': ('Task configuration is invalid.', 'Check the task configuration and input contract.'),
  'SOURCE_EMPTY': ('Source output has no records.', 'Check source filtering and dataset availability on this agent.'),
  'SOURCE_RANK_INVALID': ('A source output tensor has no row dimension.', 'Return tensors with a leading row dimension from source().'),
  'INSUFFICIENT_ROWS_FOR_HOLDOUT': ('Source output cannot form nonempty training and holdout partitions.', 'Provide more source records or adjust the holdout fraction.'),
  'SOURCE_ROW_COUNT_MISMATCH': ('Source outputs have inconsistent row counts.', 'Ensure all source outputs describe the same records.'),
  'TOKENIZER_CONFIG_INVALID': ('Tokenizer configuration is invalid.', 'Check the tokenizer configuration and required padding token.'),
  'TOKENIZER_INPUT_INVALID': ('Tokenizer input is invalid.', 'Check tokenizer input types and UTF-8 encoding.'),
  'TOKENIZER_ENCODING_FAILED': ('The tokenizer could not encode its input.', 'Check tokenizer compatibility and input preparation.'),
  'TOKENIZER_INTERNAL_ERROR': ('The tokenizer failed internally.', 'Check local diagnostics and the installed agent build.'),
  'DATASET_FIELD_INVALID': ('A dataset field does not match the task schema.', 'Check the declared field type and shape.'),
  'DATASET_TENSOR_INVALID': ('A dataset tensor is unsupported.', 'Use dense CPU tensors with resolved views.'),
  'DATASET_STORAGE_INVALID': ('Dataset tensor storage is invalid.', 'Check dataset tensor construction.'),
  'DATASET_MASK_INVALID': ('A dataset mask is invalid.', 'Use a boolean mask matching the dataset rows.'),
  'DATASET_INDEX_INVALID': ('A dataset row index is out of range.', 'Check dataset indexing and joins.'),
  'DATASET_MEMORY_LIMIT': ('Dataset preparation exceeded its memory budget.', 'Reduce the dataset slice or increase the agent total memory limit.'),
  'DATASET_SIZE_LIMIT': ('Dataset dimensions exceed supported sizes.', 'Reduce the dataset slice or field dimensions.'),
  'ALLOCATION_FAILED': ('A memory allocation failed.', 'Reduce the batch or dataset size and check available memory.'),
  'WORKER_OOM_KILLED': ('The worker exceeded its enforced memory limit.', 'Reduce task memory use or increase the agent total memory limit.'),
  'WORKER_EXIT_UNKNOWN': ('The worker stopped without a confirmed cause.', 'Inspect local process and operating system diagnostics.'),
  'WORKER_CONNECTION_LOST': ('Communication with the worker failed.', 'Inspect local worker diagnostics.'),
  'EXECUTION_DEADLINE_EXCEEDED': ('Worker execution exceeded its deadline.', 'Reduce task work or check the execution timeout.'),
}

STAGES = {
  'PLAN_DOWNLOAD': 'Plan download',
  'INPUT_STATE_DOWNLOAD': 'Input state download',
  'RESULT_UPLOAD': 'Result upload',
  'UNKNOWN': 'Unknown',
  'STARTING': 'Worker startup',
  'PLAN_LOADING': 'Plan loading',
  'DATASET_MATERIALIZATION': 'Dataset preparation',
  'MODEL_LOADING': 'Model loading',
  'STATE_LOADING': 'Input state loading',
  'DATASET_LOADING': 'Dataset loading',
  'SOURCE_PREPARATION': 'Source preparation',
  'FEDERATION': 'Federation',
  'TRAINING': 'Training',
  'EVALUATION': 'Evaluation',
  'OUTPUT_SERIALIZATION': 'Output serialization',
}


_NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_.-]{0,127}\Z")
_TYPES = {"FLOAT16", "BFLOAT16", "FLOAT32", "FLOAT64", "COMPLEX32", "COMPLEX64", "COMPLEX128", "INT8", "INT16", "INT32", "INT64", "UINT8", "UINT16", "UINT32", "CHAR", "BOOL", "STRING", "UNKNOWN"}


def _tensor(value):
  if value is None:
    return None
  if not isinstance(value, dict) or value.get("dtype") not in _TYPES:
    raise ValueError()
  shape = value.get("shape")
  if shape is not None and (not isinstance(shape, list) or len(shape) > 16
                            or any(type(n) is not int or n < 0 or n > 2**63 - 1 for n in shape)):
    raise ValueError()
  return {"dtype": value["dtype"], "shape": shape}


def safe_context(value):
  if not isinstance(value, dict):
    return None
  try:
    location = value.get("location")
    if location is not None:
      file, function, line = location["file"], location["function"], location["line"]
      if (not isinstance(file, str) or len(file) > 256 or
          any(p in (".", "..") or not re.fullmatch(r"[A-Za-z0-9_.-]+", p) for p in file.split("/")) or
          not isinstance(function, str) or not _NAME.fullmatch(function) or type(line) is not int or not 1 <= line <= 10_000_000):
        return None
      location = {"file": file, "function": function, "line": line}
    fields = value.get("fields", [])
    if not isinstance(fields, list) or len(fields) > 8:
      return None
    cleaned = []
    for item in fields:
      field = item["field"]
      kind, dataset, name = field["kind"], field.get("dataset"), field["name"]
      if kind not in ("DATASET_FIELD", "SOURCE_OUTPUT", "MODEL_PARAMETER", "MODEL_BUFFER") or not isinstance(name, str) or not _NAME.fullmatch(name):
        return None
      if dataset is not None and (not isinstance(dataset, str) or not _NAME.fullmatch(dataset) or kind != "DATASET_FIELD"):
        return None
      cleaned.append({"field": {"kind": kind, "dataset": dataset, "name": name},
                      "expected": _tensor(item.get("expected")), "actual": _tensor(item.get("actual"))})
    cleaned.sort(key=lambda item: _field_key(item["field"]))
    if len({_field_key(item["field"]) for item in cleaned}) != len(cleaned):
      return None
    result = {"location": location, "fields": cleaned}
    exhausted = value.get("retriesExhausted")
    if exhausted is not None:
      if type(exhausted) is not bool:
        return None
      result["retriesExhausted"] = exhausted
    return result
  except (KeyError, TypeError, ValueError):
    return None


def decode_context(value):
  try:
    return safe_context(json.loads(value)) if len(value) <= 32768 else None
  except (TypeError, ValueError):
    return None


def _field_key(field):
  return field["kind"], field.get("dataset") or "", field["name"]


def _field_label(field):
  subject = {"SOURCE_OUTPUT": "source", "MODEL_PARAMETER": "parameter", "MODEL_BUFFER": "buffer"}.get(field["kind"])
  return (f'{subject}["{field["name"]}"]' if subject
          else ".".join(filter(None, (field.get("dataset"), field["name"]))))


def _tensor_text(tensor):
  if tensor is None:
    return "unavailable"
  shape = "?" if tensor["shape"] is None else ", ".join(map(str, tensor["shape"]))
  return f'{tensor["dtype"].lower()}[{shape}]'


def _observation_text(item):
  expected = f'expected {_tensor_text(item["expected"])}, ' if item["expected"] is not None else ""
  return f'{_field_label(item["field"])}: {expected}{_tensor_text(item["actual"])}'


def _location_text(location):
  return f'Location: {location["file"]}:{location["line"]} — {location["function"]}()'


class AgentExecutionError(RuntimeError):
  def __init__(self, reason: str, stage: str, context=None):
    self.reason = reason if reason in REASONS else "UNKNOWN"
    self.stage = stage if stage in STAGES else "UNKNOWN"
    self.context = safe_context(context)
    self.description, self.hint = REASONS[self.reason]
    details = []
    if self.context:
      if self.context["location"]:
        details.append(_location_text(self.context["location"]))
      details.extend(_observation_text(item) for item in self.context["fields"])
    super().__init__(f"{self.description} Last confirmed stage: {STAGES[self.stage]}. {self.hint}" +
                     ("\n" + "\n".join(details) if details else ""))


def diagnostic_counts(reports):
  counts = {}
  if not isinstance(reports, list):
    return ()
  for report in reports[:65]:
    if not isinstance(report, dict):
      continue
    count = report.get("count")
    if type(count) is not int or count <= 0:
      continue
    if report.get("overflow") is True:
      counts["Other diagnostic groups"] = counts.get("Other diagnostic groups", 0) + count
      continue
    reason, stage = report.get("reason"), report.get("stage")
    reason = reason if isinstance(reason, str) and reason in REASONS else "UNKNOWN"
    stage = stage if isinstance(stage, str) and stage in STAGES else "UNKNOWN"
    if stage in ("PLAN_DOWNLOAD", "INPUT_STATE_DOWNLOAD", "RESULT_UPLOAD"):
      label = f"{STAGES[stage]} failed — {REASONS[reason][0]}"
      if report.get("retriesExhausted") is True:
        label += " Retries exhausted."
      label = label.removesuffix(".")
      counts[label] = counts.get(label, 0) + count
      continue
    label = f"{reason}: {REASONS[reason][0]} Last confirmed stage: {STAGES[stage]}. {REASONS[reason][1]}"
    refs = report.get("fields") or []
    context = safe_context({"location": report.get("location"), "fields": [{"field": f} for f in refs]}) if isinstance(refs, list) else None
    if context:
      if context["location"]:
        label += "\n" + _location_text(context["location"])
      if context["fields"]:
        label += "\nFields: " + ", ".join(_field_label(item["field"]) for item in context["fields"])
      examples = report.get("examples") or []
      for example in examples[:3] if isinstance(examples, list) else []:
        if not isinstance(example, dict) or type(example.get("count")) is not int or example["count"] <= 0:
          continue
        detail = safe_context({"fields": example.get("fields")})
        if detail and [item["field"] for item in detail["fields"]] == [item["field"] for item in context["fields"]]:
          label += f'\nExample ({example["count"]} reports): ' + "; ".join(_observation_text(item) for item in detail["fields"])
      other = report.get("otherCount")
      if examples and type(other) is int and other > 0:
        label += f"\nOther variations: {other} reports"
    counts[label] = counts.get(label, 0) + count
  return tuple(sorted(counts.items()))
