"""Explicit, typed local simulation.

``ifed.Simulation`` runs a real local IFED stack (driver + assigner + executor +
agents + Temporal + sandbox) from typed configuration — no user-authored YAML.
It is a context manager that owns the server: on exit it cancels tasks created
through its clients, stops the server, and deletes the generated configuration.

    groups = [ifed.AgentGroup([ifed.InlineRecords("Points", {"x": "float32"}, [{"x": 1.0}])])]
    with ifed.Simulation(groups) as sim:
        client = sim.client()
        run = client.create_task(task)
        ...

Datasets are described with :class:`InlineRecords`, :class:`LocalData`, or
:class:`UrlData` and map onto the effective standalone simulation vocabulary
(population, instance count, split, version, dataset name/schema, formats,
source paths/URLs, positive limits). Inert deployment-only ``shard`` and unused
writer ``retention`` are intentionally excluded.
"""

import os
import shutil
import tempfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

import yaml

from ifed._http import DriverHttp
from ifed._simulator import LocalSimulator
from ifed.client import Client
from ifed.errors import ConfigurationError

_JSON_SCALARS = (str, int, float, bool, type(None))
_DATASET_FORMATS = ("safetensors", "parquet", "ifed")


def _check_schema(schema: Dict[str, str], *, required: bool) -> Optional[Dict[str, str]]:
  if schema is None:
    if required:
      raise ValueError("a non-empty schema is required")
    return None
  if not isinstance(schema, dict) or not schema:
    raise ValueError("schema must be a non-empty mapping of field name -> type")
  for name, typ in schema.items():
    if not isinstance(name, str) or not name or not isinstance(typ, str) or not typ:
      raise ValueError("schema keys and values must be non-empty strings")
  return dict(schema)


def _check_format(fmt: Optional[str]) -> Optional[str]:
  if fmt is None:
    return None
  if fmt not in _DATASET_FORMATS:
    raise ValueError(f"format must be one of {_DATASET_FORMATS}, got {fmt!r}")
  return fmt


def _check_limit(limit: Optional[int]) -> Optional[int]:
  if limit is None:
    return None
  if not isinstance(limit, int) or isinstance(limit, bool) or limit < 1:
    raise ValueError("limit must be a positive integer or None")
  return limit


def _json_compatible(value: Any) -> bool:
  if isinstance(value, _JSON_SCALARS):
    return True
  if isinstance(value, (list, tuple)):
    return all(_json_compatible(v) for v in value)
  if isinstance(value, dict):
    return all(isinstance(k, str) and _json_compatible(v) for k, v in value.items())
  return False


class SimulationDataset:
  """Base for a typed simulation dataset source."""

  def _to_dict(self) -> Dict[str, Any]:  # pragma: no cover - overridden
    raise NotImplementedError


@dataclass(frozen=True)
class InlineRecords(SimulationDataset):
  """Inline records with an explicit schema (JSON-compatible values only)."""

  name: str
  schema: Dict[str, str]
  values: List[Dict[str, Any]]
  limit: Optional[int] = None

  def __post_init__(self) -> None:
    if not isinstance(self.name, str) or not self.name:
      raise ValueError("dataset name must be a non-empty string")
    object.__setattr__(self, "schema", _check_schema(self.schema, required=True))
    if not isinstance(self.values, list) or not all(isinstance(r, dict) for r in self.values):
      raise ValueError("values must be a list of record dicts")
    if not _json_compatible(self.values):
      raise ValueError("inline values must be JSON-compatible (no tensors/objects)")
    object.__setattr__(self, "limit", _check_limit(self.limit))

  def _to_dict(self) -> Dict[str, Any]:
    d: Dict[str, Any] = {"name": self.name, "schema": self.schema, "values": self.values}
    if self.limit is not None:
      d["limit"] = self.limit
    return d


@dataclass(frozen=True)
class LocalData(SimulationDataset):
  """A dataset loaded from a local file/dir (relative paths freeze against CWD)."""

  name: str
  path: str
  schema: Optional[Dict[str, str]] = None
  format: Optional[str] = None
  limit: Optional[int] = None

  def __post_init__(self) -> None:
    if not isinstance(self.name, str) or not self.name:
      raise ValueError("dataset name must be a non-empty string")
    if not isinstance(self.path, str) or not self.path:
      raise ValueError("path must be a non-empty string")
    # Freeze relative paths against the CWD at configuration time.
    object.__setattr__(self, "path", str(Path(self.path).expanduser().resolve()))
    object.__setattr__(self, "schema", _check_schema(self.schema, required=False))
    object.__setattr__(self, "format", _check_format(self.format))
    object.__setattr__(self, "limit", _check_limit(self.limit))

  def _to_dict(self) -> Dict[str, Any]:
    d: Dict[str, Any] = {"name": self.name, "path": self.path}
    if self.schema is not None:
      d["schema"] = self.schema
    if self.format is not None:
      d["format"] = self.format
    if self.limit is not None:
      d["limit"] = self.limit
    return d


@dataclass(frozen=True)
class UrlData(SimulationDataset):
  """A dataset downloaded from an http/https/gs URL. IFED format is not supported."""

  name: str
  url: str
  schema: Optional[Dict[str, str]] = None
  format: Optional[str] = None
  limit: Optional[int] = None

  def __post_init__(self) -> None:
    if not isinstance(self.name, str) or not self.name:
      raise ValueError("dataset name must be a non-empty string")
    if not isinstance(self.url, str) or not self.url:
      raise ValueError("url must be a non-empty string")
    object.__setattr__(self, "schema", _check_schema(self.schema, required=False))
    fmt = _check_format(self.format)
    if fmt == "ifed":
      raise ValueError("URL-backed datasets cannot use the 'ifed' format")
    object.__setattr__(self, "format", fmt)
    object.__setattr__(self, "limit", _check_limit(self.limit))

  def _to_dict(self) -> Dict[str, Any]:
    d: Dict[str, Any] = {"name": self.name, "url": self.url}
    if self.schema is not None:
      d["schema"] = self.schema
    if self.format is not None:
      d["format"] = self.format
    if self.limit is not None:
      d["limit"] = self.limit
    return d


@dataclass(frozen=True)
class AgentGroup:
  """A group of simulated agents that share a dataset set."""

  datasets: Tuple[SimulationDataset, ...]
  instances: int = 1
  population: str = "/"
  split: bool = False
  version: Optional[str] = None

  def __post_init__(self) -> None:
    datasets = tuple(self.datasets)
    if not datasets or not all(isinstance(d, SimulationDataset) for d in datasets):
      raise ValueError("datasets must be a non-empty sequence of simulation datasets")
    object.__setattr__(self, "datasets", datasets)
    if not isinstance(self.instances, int) or isinstance(self.instances, bool) or self.instances < 1:
      raise ValueError("instances must be a positive integer")
    if not isinstance(self.population, str) or not self.population:
      raise ValueError("population must be a non-empty string")
    if not isinstance(self.split, bool):
      raise ValueError("split must be a bool")

  def _to_dict(self) -> Dict[str, Any]:
    d: Dict[str, Any] = {
      "datasets": [ds._to_dict() for ds in self.datasets],
      "population": self.population,
      "instances": self.instances,
      "split": self.split,
    }
    if self.version is not None:
      d["version"] = self.version
    return d


def build_simulation_groups(groups) -> List[Dict[str, Any]]:
  """Serialize typed agent groups to the ``parseAgents`` list-of-groups form."""
  groups = list(groups)
  if not groups or not all(isinstance(g, AgentGroup) for g in groups):
    raise ValueError("groups must be a non-empty sequence of ifed.AgentGroup")
  return [g._to_dict() for g in groups]


class Simulation:
  """A context-managed local IFED simulation started from typed configuration."""

  def __init__(self, groups, *, startup_timeout: float = 300):
    if os.environ.get("IFED_RUN_ACTIVE"):
      raise ConfigurationError(
        "ifed.Simulation cannot be used while an `ifed run` reporting capability is active; "
        "the runner owns the target. Use sim.client()/ifed.Client(server=IFED_SERVER) instead."
      )
    self._groups = build_simulation_groups(groups)
    self._startup_timeout = startup_timeout
    self._config_dir: Optional[Path] = None
    self._sim: Optional[LocalSimulator] = None
    self._clients: List[Client] = []

  @property
  def endpoint(self) -> str:
    if self._sim is None:
      raise ConfigurationError("simulation is not started; use it as a context manager")
    return self._sim.endpoint

  def __enter__(self) -> "Simulation":
    self._config_dir = Path(tempfile.mkdtemp(prefix="ifed-sim-"))
    yaml_path = self._config_dir / "simulation.yaml"
    with open(yaml_path, "w") as f:
      yaml.safe_dump(self._groups, f, sort_keys=False)
    try:
      self._sim = LocalSimulator(
        str(yaml_path),
        work_dir=str(self._config_dir / "work"),
        startup_timeout=self._startup_timeout,
      ).start()
    except Exception:
      self._cleanup_config()
      raise
    return self

  def client(self, **kwargs) -> Client:
    """A client bound to this simulation's endpoint. Multiple are allowed; the
    server outlives any single client's ``close()``."""
    client = Client(server=self.endpoint, **kwargs)
    self._clients.append(client)
    return client

  def __exit__(self, *exc) -> bool:
    # Ownership order: cancel known tasks, stop the server, delete generated config.
    self._cancel_tasks()
    if self._sim is not None:
      try:
        self._sim.close()
      finally:
        self._sim = None
    self._cleanup_config()
    return False

  def _cancel_tasks(self) -> None:
    for client in self._clients:
      http: DriverHttp = client._http
      for task_id in client._created_task_ids:
        try:
          http.json("POST", f"/driver/v1/tasks/{task_id}:cancel", {"force": False})
        except Exception:
          pass  # best-effort; teardown must not raise

  def _cleanup_config(self) -> None:
    if self._config_dir is not None:
      shutil.rmtree(self._config_dir, ignore_errors=True)
      self._config_dir = None
