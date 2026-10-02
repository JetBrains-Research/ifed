"""The driver's FederatedTask JSON. Pure builders: no I/O, no environment reads."""

import re

# Int.MAX_VALUE — the open bound population.VersionRange uses for a wildcard side.
MAX = 2147483647

_INT_MIN = -2147483648

ENGINE_TYPE = "PYTORCH"

# DriverService.kt's MAX_SLICE.
MAX_SLICE = 10_000_000

# DriverService.kt's MAX_ITERATION_CARDINALITY.
MAX_ITERATION_CARDINALITY = 10_000

# Validation does not look at artifact references, so a caller may leave them empty.
EMPTY_REF = {"path": "", "checksum": ""}


def _as_list(value):
  """Jackson's ACCEPT_SINGLE_VALUE_AS_ARRAY, client-side. A comma in a str is not a separator."""
  if value is None:
    return None
  if isinstance(value, str):
    return [value]
  return list(value)


def sanitize_project(raw: str) -> str:
  """Coerce a derived name to the meter allowlist ``^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$``."""
  return re.sub(r"[^A-Za-z0-9._-]", ".", raw).lstrip("._-")[:128] or "ifed"


def version_range(spec: str) -> dict:
  """Parse a range spec exactly as ``population.VersionRange.of`` does."""
  if ".." in spec:
    parts = spec.split("..")
    if len(parts) != 2:
      raise ValueError(f"Invalid range format: {spec}")
    low = _min_version() if not parts[0] else (
      _wildcard(parts[0])["min"] if "*" in parts[0] else _version(parts[0])
    )
    high = _max_version() if not parts[1] else (
      _wildcard(parts[1])["max"] if "*" in parts[1] else _version(parts[1])
    )
    return _range(low, high)
  if "*" in spec:
    return _wildcard(spec)
  return _range(_version(spec), _version(spec))


def requirements(
  *,
  cpu_count=None,
  memory_mb=None,
  disk_available_mb=None,
  gpu=None,
  gpu_memory_mb=None,
  sandbox_heap_mb=None,
  platform=None,
  arch=None,
  gpu_name=None,
  gpu_device=None,
  runtime_version=None,
  engine_version=None,
) -> dict:
  """The Requirements block: CLI flag names snake_cased, ``None`` values omitted."""
  if gpu_device is not None:
    if gpu_device not in ("cuda", "mps"):
      raise ValueError("gpu_device must be 'cuda' or 'mps'.")
    if gpu is False:
      raise ValueError("gpu_device conflicts with gpu=False.")
    gpu = True
  values = {
    "cpuCount": cpu_count,
    "memoryMb": memory_mb,
    "diskAvailableMb": disk_available_mb,
    "gpu": gpu,
    "gpuMemoryMb": gpu_memory_mb,
    "sandboxHeapMb": sandbox_heap_mb,
    "os": _as_list(platform),
    "arch": _as_list(arch),
    "gpuName": _as_list(gpu_name),
    "gpuDevice": gpu_device,
    "runtimeVersion": runtime_version,
    "engineVersion": _as_list(engine_version),
  }
  # A range is the wire format, so a malformed pin fails here rather than at submit.
  if values["runtimeVersion"] is not None:
    version_range(values["runtimeVersion"])
  for spec in values["engineVersion"] or ():
    version_range(spec)
  return {name: value for name, value in values.items() if value is not None}


def dataset_fields(config: dict) -> dict:
  """The compiled schemas as availability types, including per-record dimensions."""
  out = {}
  for name, entry in (config.get("datasets") or {}).items():
    out[name] = {
      field["name"]: field["type"] + (
        "[" + ",".join(map(str, field["shape"])) + "]" if field.get("shape") else ""
      )
      for field in entry.get("fields") or ()
    }
  return out


def validate_datasets(overrides=None) -> None:
  """The DataAvailabilityPolicy rules that need no schema, so a bad ref fails before the compile."""
  for ref in overrides or ():
    if ref.min_count < 0:
      raise ValueError(f"minCount must be >= 0: dataset={ref.name}, minCount={ref.min_count}")
    if ref.slice is None:
      continue
    if ref.slice <= 0:
      raise ValueError(f"slice must be positive: dataset={ref.name}, slice={ref.slice}")
    if ref.slice < ref.min_count:
      raise ValueError(
        f"slice must be >= minCount: dataset={ref.name}, slice={ref.slice}, "
        f"minCount={ref.min_count}"
      )
    if ref.slice > MAX_SLICE:
      raise ValueError(f"slice must be <= {MAX_SLICE}: dataset={ref.name}, slice={ref.slice}")


def validate_slice(ref, inferred: dict) -> None:
  """``slice`` is a physical-dataset knob; builders and generators have none."""
  if ref.slice is None:
    return
  if (ref.alias or ref.name) not in inferred and ref.name not in inferred:
    raise ValueError(
      f"slice is only supported on physical datasets: dataset={ref.name}. Builders inherit "
      f"slicing from their source dataset; generators use their own stopping logic and "
      f"IFED_GENERATOR_LIMIT."
    )


def validate_dataset_names(overrides, declared: list) -> None:
  """The ``datasets=`` overrides name datasets the plan declares — checked before the compile."""
  inferred = {name: [] for name in declared}
  for ref in overrides or ():
    _dataset_key(ref, inferred)


def data_availability_policies(inferred: dict, overrides=None) -> list:
  """One policy per inferred dataset; a matching ``FederatedDataset`` overrides its fields."""
  validate_datasets(overrides)
  by_key = {}
  for ref in overrides or ():
    validate_slice(ref, inferred)
    key = _dataset_key(ref, inferred)
    if key in by_key:
      raise ValueError(
        f"Two dataset overrides resolve to '{key}': '{by_key[key].name}' and '{ref.name}'. "
        f"Keep one, or set alias= to separate them."
      )
    by_key[key] = ref
  policies = []
  for name, fields in inferred.items():
    ref = by_key.get(name)
    policies.append({
      "dataset": ref.name if ref else name,
      "version": ref.version if ref else None,
      "minCount": ref.min_count if ref else 1,
      "fields": fields,
      "slice": ref.slice if ref else None,
    })
  return policies


def metrics_spec(backend, project, default_project: str):
  """MetricsSpec needs both fields, so an omitted project falls back to the plan's name."""
  if backend is None:
    return None
  return {"backend": backend, "project": project or sanitize_project(default_project)}


def iteration_spec(*, after: int, source_state: dict, cardinality=None) -> dict:
  """The FederatedIterationSpec body, with the checks ``DriverService.validateIteration`` runs."""
  if after < 0:
    raise ValueError(f"afterIteration must be >= 0, got {after}.")
  path = source_state.get("path") or ""
  if not path or path.startswith("/") or ".." in path:
    raise ValueError(f"sourceState.path must be a relative path without '..', got '{path}'.")
  if not source_state.get("checksum"):
    # An empty checksum makes agents skip verification, so the driver refuses it.
    raise ValueError(f"sourceState.checksum is required for '{path}'.")
  body = {"afterIteration": after, "sourceState": {"path": path, "checksum": source_state["checksum"]}}
  if cardinality is not None:
    if cardinality < 1 or cardinality > MAX_ITERATION_CARDINALITY:
      raise ValueError(
        f"cardinality must be between 1 and {MAX_ITERATION_CARDINALITY}, got {cardinality}."
      )
    body["cardinality"] = cardinality
  return body


def task(
  *,
  population: str,
  cardinality: int,
  version,
  runtime: dict,
  server_plan: dict,
  agent_plan: dict,
  source_state,
  data_availability: list,
  assign_separation,
  require: dict,
  iterations: int,
  metrics=None,
) -> dict:
  """The FederatedTask body, assembled as ``TaskRunCmd.buildTask`` assembles it.

  ``source_state`` is ``None`` for a client-driven task, which the driver rejects if it carries one.
  """
  body = {
    "population": {
      "name": population,
      "cardinality": cardinality,
      "version": version_range("*" if version is None else version),
    },
    "computation": {
      "engine": {"type": ENGINE_TYPE, "runtime": dict(runtime)},
      "workDir": "",
      "serverPlan": server_plan,
      "agentPlan": agent_plan,
      "sourceState": source_state,
      "policy": {
        "dataAvailability": data_availability,
        "assignSeparation": {"iterationDelta": assign_separation or 0},
        "require": require,
      },
    },
    "iterationCount": iterations,
  }
  if metrics is not None:
    body["metrics"] = metrics
  return body


def _dataset_key(ref, inferred: dict) -> str:
  key = ref.alias or ref.name
  if key in inferred:
    return key
  if ref.name in inferred:
    return ref.name
  raise ValueError(
    f"Unknown dataset '{ref.name}' in datasets=: the plan declares "
    f"{sorted(inferred)}. Fix the name, set alias= to the declared class, or drop the override."
  )


def _v(major: int, minor: int, patch: int) -> dict:
  return {"major": major, "minor": minor, "patch": patch}


def _min_version() -> dict:
  return _v(0, 0, 0)


def _max_version() -> dict:
  return _v(MAX, MAX, MAX)


def _text(version: dict) -> str:
  return f"{version['major']}.{version['minor']}.{version['patch']}"


def _order(version: dict) -> tuple:
  return version["major"], version["minor"], version["patch"]


def _range(low: dict, high: dict) -> dict:
  if _order(low) > _order(high):
    raise ValueError(
      f"Invalid version range: min ({_text(low)}) must be <= max ({_text(high)})"
    )
  return {"min": low, "max": high}


def _parse_int(text: str):
  """Kotlin's ``String.toIntOrNull``: strict digits, 32-bit bounded."""
  if not re.fullmatch(r"[-+]?[0-9]+", text):
    return None
  value = int(text)
  return value if _INT_MIN <= value <= MAX else None


def _component(parts: list, index: int):
  if index >= len(parts) or parts[index] == "*":
    return None
  return _parse_int(parts[index])


def _version(spec: str) -> dict:
  if not spec.strip():
    raise ValueError("Version string cannot be blank")
  parts = spec.split(".")
  if len(parts) > 3:
    raise ValueError(f"Version must have at most 3 components: {spec}")
  out = {}
  for key, index in (("major", 0), ("minor", 1), ("patch", 2)):
    value = _parse_int(parts[index]) if index < len(parts) else 0
    if value is None:
      raise ValueError(f"Invalid version format '{spec}': components must be integers")
    out[key] = value
  return out


def _wildcard(spec: str) -> dict:
  if spec == "*":
    return _range(_min_version(), _max_version())
  parts = spec.split(".")
  major = _component(parts, 0)
  minor = _component(parts, 1)
  patch = _component(parts, 2)
  if major is None:
    return _range(_min_version(), _max_version())
  if minor is None:
    return _range(_v(major, 0, 0), _v(major, MAX, MAX))
  if patch is None:
    return _range(_v(major, minor, 0), _v(major, minor, MAX))
  return _range(_v(major, minor, patch), _v(major, minor, patch))
