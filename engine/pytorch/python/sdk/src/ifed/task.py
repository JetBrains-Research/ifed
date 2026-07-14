"""Native IFED task values and driver payload serialization."""

from dataclasses import dataclass, field
from typing import Any, Optional, Tuple

from ifed._bundle import data_availability_from_config

_INT_MAX = 2**31 - 1
_UNSET = object()


def _dataset_name(dataset) -> str:
  if isinstance(dataset, type):
    dataset = dataset.__name__
  if not isinstance(dataset, str) or not dataset:
    raise ValueError("dataset must be a non-empty name or Dataset class")
  return dataset


def _version_part(value: str, *, upper: bool) -> dict:
  if value == "*":
    return {"major": _INT_MAX if upper else 0, "minor": _INT_MAX if upper else 0,
            "patch": _INT_MAX if upper else 0}
  parts = value.split(".")
  if len(parts) > 3 or not parts:
    raise ValueError(f"invalid version: {value!r}")
  numbers = []
  wildcard = False
  for part in parts:
    if part == "*":
      wildcard = True
      numbers.append(_INT_MAX if upper else 0)
    elif wildcard:
      raise ValueError(f"version wildcards must be trailing: {value!r}")
    else:
      try:
        number = int(part)
      except ValueError as e:
        raise ValueError(f"invalid version: {value!r}") from e
      if number < 0:
        raise ValueError(f"version components must be non-negative: {value!r}")
      numbers.append(number)
  numbers.extend([_INT_MAX if upper and wildcard else 0] * (3 - len(numbers)))
  return {"major": numbers[0], "minor": numbers[1], "patch": numbers[2]}


def _version_range(value: str) -> dict:
  if not isinstance(value, str) or not value:
    raise ValueError("version must be a non-empty version-range string")
  if value.count("..") > 1:
    raise ValueError(f"invalid version range: {value!r}")
  if ".." in value:
    lower, upper = value.split("..")
    minimum = _version_part(lower, upper=False) if lower else _version_part("*", upper=False)
    maximum = _version_part(upper, upper=True) if upper else _version_part("*", upper=True)
  elif "*" in value:
    minimum = _version_part(value, upper=False)
    maximum = _version_part(value, upper=True)
  else:
    minimum = maximum = _version_part(value, upper=False)
  if tuple(minimum.values()) > tuple(maximum.values()):
    raise ValueError(f"invalid version range: {value!r}")
  return {"min": minimum, "max": maximum}


def _string_tuple(value, name: str) -> Optional[Tuple[str, ...]]:
  if value is None:
    return None
  if isinstance(value, str):
    value = (value,)
  else:
    value = tuple(value)
  if not all(isinstance(item, str) and item for item in value):
    raise ValueError(f"{name} must contain non-empty strings")
  return value


@dataclass(frozen=True)
class Population:
  """The native IFED population selected for every task iteration."""

  name: str
  cardinality: int
  version: str = "*"

  def __post_init__(self) -> None:
    if not isinstance(self.name, str) or not self.name:
      raise ValueError("population name must be a non-empty string")
    if not isinstance(self.cardinality, int) or self.cardinality < 1:
      raise ValueError("population cardinality must be >= 1")
    _version_range(self.version)

  def _driver_value(self) -> dict:
    return {
      "name": self.name,
      "cardinality": self.cardinality,
      "version": _version_range(self.version),
    }


@dataclass(frozen=True)
class AssignSeparationPolicy:
  """Minimum number of intervening iterations before an agent is assignable."""

  iteration_delta: int = 0

  def __post_init__(self) -> None:
    if not isinstance(self.iteration_delta, int) or self.iteration_delta < 0:
      raise ValueError("iteration_delta must be >= 0")

  def _driver_value(self) -> dict:
    return {"iterationDelta": self.iteration_delta}


@dataclass(frozen=True)
class DataAvailability:
  """An explicit restriction over a dataset inferred from the compiled plan."""

  dataset: str | type
  version: Optional[str] = None
  min_count: int = 0
  slice: Optional[int] = None

  def __post_init__(self) -> None:
    object.__setattr__(self, "dataset", _dataset_name(self.dataset))
    if self.version is not None:
      _version_range(self.version)
    if not isinstance(self.min_count, int) or self.min_count < 0:
      raise ValueError("min_count must be >= 0")
    if self.slice is not None:
      if not isinstance(self.slice, int) or self.slice < 1:
        raise ValueError("slice must be >= 1")
      if self.slice < self.min_count:
        raise ValueError("slice must be >= min_count")

  def _override(self) -> dict:
    return {"version": self.version, "minCount": self.min_count, "slice": self.slice}


@dataclass(frozen=True)
class Requirements:
  """Native agent capability restrictions for a computation."""

  cpu_count: Optional[int] = None
  memory_mb: Optional[int] = None
  disk_available_mb: Optional[int] = None
  gpu: Optional[bool] = None
  gpu_memory_mb: Optional[int] = None
  sandbox_heap_mb: Optional[int] = None
  os: Optional[Tuple[str, ...]] = None
  arch: Optional[Tuple[str, ...]] = None
  gpu_name: Optional[Tuple[str, ...]] = None
  runtime_version: Optional[str] = None
  engine_version: Optional[Tuple[str, ...]] = None

  def __post_init__(self) -> None:
    for name in (
      "cpu_count", "memory_mb", "disk_available_mb", "gpu_memory_mb", "sandbox_heap_mb",
    ):
      value = getattr(self, name)
      if value is not None and (not isinstance(value, int) or value < 0):
        raise ValueError(f"{name} must be a non-negative integer")
    if self.gpu is not None and not isinstance(self.gpu, bool):
      raise ValueError("gpu must be a bool or None")
    for name in ("os", "arch", "gpu_name", "engine_version"):
      object.__setattr__(self, name, _string_tuple(getattr(self, name), name))
    if self.runtime_version is not None:
      _version_range(self.runtime_version)

  def _driver_value(self) -> dict:
    values = {
      "cpuCount": self.cpu_count,
      "memoryMb": self.memory_mb,
      "diskAvailableMb": self.disk_available_mb,
      "gpu": self.gpu,
      "gpuMemoryMb": self.gpu_memory_mb,
      "sandboxHeapMb": self.sandbox_heap_mb,
      "os": list(self.os) if self.os is not None else None,
      "arch": list(self.arch) if self.arch is not None else None,
      "gpuName": list(self.gpu_name) if self.gpu_name is not None else None,
      "runtimeVersion": self.runtime_version,
      "engineVersion": list(self.engine_version) if self.engine_version is not None else None,
    }
    return {name: value for name, value in values.items() if value is not None}


@dataclass(frozen=True)
class ComputationPolicy:
  """Native computation restrictions, independent of model compilation."""

  data_availability: Tuple[DataAvailability, ...] = ()
  assign_separation: AssignSeparationPolicy = field(default_factory=AssignSeparationPolicy)
  requirements: Requirements = field(default_factory=Requirements)

  def __post_init__(self) -> None:
    policies = tuple(self.data_availability)
    if not all(isinstance(policy, DataAvailability) for policy in policies):
      raise ValueError("data_availability entries must be DataAvailability values")
    if len({policy.dataset for policy in policies}) != len(policies):
      raise ValueError("data_availability may contain each dataset only once")
    object.__setattr__(self, "data_availability", policies)
    if not isinstance(self.assign_separation, AssignSeparationPolicy):
      raise ValueError("assign_separation must be an AssignSeparationPolicy")
    if not isinstance(self.requirements, Requirements):
      raise ValueError("requirements must be a Requirements value")


@dataclass(frozen=True)
class Task:
  """A declarative IFED task using a compiled engine-specific plan.

  ``iterations`` is a positive integer, or ``None`` for an unbounded interactive
  task (finished explicitly via ``Run.complete()``). ``idle_deadline`` (seconds,
  optional) bounds only the time spent waiting for round input.
  """

  plan: Any
  population: Population
  policy: ComputationPolicy = field(default_factory=ComputationPolicy)
  iterations: Optional[int] = 1
  interactive: bool = False
  initial_state: Any = field(default=_UNSET, repr=False, compare=False)
  round_input_timeout: int = 3600
  idle_deadline: Optional[int] = None

  def __post_init__(self) -> None:
    for attribute in ("engine", "agent_plan", "server_plan", "config_json", "result_cls", "work_dir"):
      if not hasattr(self.plan, attribute):
        raise ValueError(f"plan must be a compiled engine plan with {attribute}")
    if not isinstance(self.population, Population):
      raise ValueError("population must be a Population")
    if not isinstance(self.policy, ComputationPolicy):
      raise ValueError("policy must be a ComputationPolicy")
    if self.iterations is None:
      if not self.interactive:
        raise ValueError("iterations=None (unbounded) is only valid for interactive tasks")
    elif not isinstance(self.iterations, int) or isinstance(self.iterations, bool) or self.iterations < 1:
      raise ValueError("iterations must be a positive integer or None")
    if not isinstance(self.interactive, bool):
      raise ValueError("interactive must be a bool")
    if not isinstance(self.round_input_timeout, int) or self.round_input_timeout < 1:
      raise ValueError("round_input_timeout must be >= 1")
    if self.idle_deadline is not None and (not isinstance(self.idle_deadline, int) or self.idle_deadline < 1):
      raise ValueError("idle_deadline must be a positive integer of seconds or None")
    if self.interactive and self.initial_state is not _UNSET:
      raise ValueError("initial_state is only valid for non-interactive tasks")


def driver_task_spec(
  task: Task, *, server_plan: dict, agent_plan: dict, source_state: Optional[dict],
  task_id: Optional[str] = None,
) -> dict:
  """Materialize a native driver request from a task and uploaded artifacts."""
  overrides = {policy.dataset: policy._override() for policy in task.policy.data_availability}
  return {
    "taskId": task_id,
    "population": task.population._driver_value(),
    "computation": {
      "engine": {"type": task.plan.engine},
      "workDir": "tasks",
      "serverPlan": server_plan,
      "agentPlan": agent_plan,
      "sourceState": source_state,
      "policy": {
        "dataAvailability": data_availability_from_config(task.plan.config_json, overrides),
        "assignSeparation": task.policy.assign_separation._driver_value(),
        "require": task.policy.requirements._driver_value(),
      },
    },
    "iterationCount": task.iterations,
    "interactive": task.interactive,
    "roundInputTimeoutSeconds": task.round_input_timeout,
    "idleDeadlineSeconds": task.idle_deadline,
  }