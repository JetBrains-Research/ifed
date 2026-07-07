"""Normalize a caller's dataset spec into an IFED ``simulation.yaml``.

Simulation mode hands the spec to a real ``ifed server --agents`` process, which
loads every format (``values``/``parquet``/``safetensors``/``ifed``/``url``)
Kotlin-side via ``AgentHiveControl``. So this module only *shapes* the spec into
the agent-group form ``parseAgents`` expects — it never reads dataset bytes.

Accepted inputs (the same ``DatasetYamlSpec`` vocabulary the folder workflow uses):

- a path to a YAML file (``simulation.yaml`` agent-group form, or a flat
  ``datasets.yaml`` list of dataset specs);
- a Python list of agent-group dicts (each with a ``datasets`` key);
- a Python list of dataset-spec dicts (each with a ``name`` key) — wrapped into a
  single agent group split across ``cardinality`` instances.
"""

import os
from typing import Any, List

import yaml

from ifed_client._http import DriverError


def _load(datasets: Any) -> Any:
  if isinstance(datasets, (str, os.PathLike)):
    with open(datasets) as f:
      return yaml.safe_load(f)
  return datasets


def _as_groups(spec: Any, *, population: str, cardinality: int) -> List[dict]:
  if spec is None:
    raise DriverError("simulation mode needs a non-empty datasets spec")
  if isinstance(spec, dict):
    spec = [spec]
  if not isinstance(spec, list) or not spec:
    raise DriverError(f"datasets spec must be a non-empty list or dict, got {type(spec).__name__}")

  is_group = all(isinstance(item, dict) and "datasets" in item for item in spec)
  is_flat = all(isinstance(item, dict) and "name" in item for item in spec)

  if is_group:
    groups = [dict(item) for item in spec]
  elif is_flat:
    # A flat datasets.yaml → one agent group, split across `cardinality` agents.
    groups = [{"datasets": spec, "instances": cardinality, "split": True}]
  else:
    raise DriverError(
      "datasets spec entries must be either agent groups (with a 'datasets' key) "
      "or dataset specs (with a 'name' key), not a mix"
    )

  for group in groups:
    group.setdefault("population", population)
  return groups


def write_simulation_yaml(datasets: Any, target: str, *, population: str, cardinality: int) -> str:
  """Resolve the caller's spec to agent groups and write them as a simulation.yaml."""
  groups = _as_groups(_load(datasets), population=population, cardinality=cardinality)
  with open(target, "w") as f:
    yaml.safe_dump(groups, f, sort_keys=False)
  return target
