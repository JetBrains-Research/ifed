"""Plan-artifact builders for interactive tasks.

Compiles the model (via the standard ``ifed_compiler`` pipeline) and packs the
two artifacts the platform consumes:

- **agent plan zip**: ``model.pt`` + ``config.json`` (PytorchAgentPlanBundle
  layout).
- **server plan zip**: ``callbacks.pkl`` (the four lifecycle callbacks,
  cloudpickled) + ``env/pyproject.toml`` (drives the executor's per-task
  venv; must resolve against the deployment's package catalog).
"""

import contextlib
import inspect
import json
import os
import sys
import zipfile
from typing import Optional, get_type_hints

import cloudpickle
import torch

import ifed._defaults as _defaults
from ifed.functional import FunctionalModel
from ifed._defaults import make_default_callbacks

CALLBACK_NAMES = ("init", "prepare", "aggregate", "finalize")


def compile_model(model, work_dir: str) -> tuple[str, str]:
  """Compile a FunctionalModel (or an existing plan dir/file) and return
  (model_pt_path, config_json_path)."""
  from ifed_compiler import compile_plan

  if isinstance(model, FunctionalModel):
    plan_source = model.generate_plan(os.path.join(work_dir, "plan"))
  elif isinstance(model, (str, os.PathLike)):
    plan_source = str(model)
  else:
    raise ValueError(
      f"model must be an ifed.FunctionalModel or a plan path; got {type(model).__name__}"
    )
  build_dir = os.path.join(work_dir, "build")
  compile_plan(plan_source, output_dir=build_dir)
  return (
    os.path.join(build_dir, "agent", "model.pt"),
    os.path.join(build_dir, "agent", "config.json"),
  )


def build_agent_plan(model_pt: str, config_json: str, target: str) -> str:
  with zipfile.ZipFile(target, "w", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.write(model_pt, "model.pt")
    zf.write(config_json, "config.json")
  return target


def resolve_callbacks(model, init=None, prepare=None, aggregate=None, finalize=None) -> dict:
  """Merge caller-supplied callbacks with the defaults."""
  defaults = None
  supplied = {"init": init, "prepare": prepare, "aggregate": aggregate, "finalize": finalize}
  if not all(supplied.values()):
    if not isinstance(model, FunctionalModel):
      missing = [name for name, fn in supplied.items() if fn is None]
      raise ValueError(
        f"callbacks {missing} not supplied and defaults are only available for "
        "FunctionalModel (they need the params template)"
      )
    defaults = make_default_callbacks(model.params)
  return {
    name: supplied[name] if supplied[name] is not None else defaults[name]
    for name in CALLBACK_NAMES
  }


def result_class_of(callbacks) -> Optional[type]:
  """The type run_iteration reconstructs results as: finalize's return hint."""
  try:
    hint = get_type_hints(callbacks["finalize"]).get("return")
  except Exception:
    return None
  return hint if isinstance(hint, type) else None


def round_input_class_of(callbacks) -> Optional[type]:
  """The round-input type: prepare's first parameter hint (for validation)."""
  prepare = callbacks["prepare"]
  try:
    hints = get_type_hints(prepare)
  except Exception:
    return None
  params = list(inspect.signature(prepare).parameters)
  return hints.get(params[0]) if params else None


def _pyproject_source(extra_requirements=()) -> str:
  from importlib import metadata

  def _pin(dist: str) -> str:
    try:
      return f"{dist}=={metadata.version(dist)}"
    except metadata.PackageNotFoundError:
      return dist

  torch_version = torch.__version__.split("+")[0]
  python_version = f"=={sys.version_info.major}.{sys.version_info.minor}.*"
  deps = [
    f"torch=={torch_version}",
    _pin("cloudpickle"),
    *extra_requirements,
  ]
  dep_lines = "\n".join(f'    "{d}",' for d in deps)
  return (
    "[project]\n"
    'name = "ifed-interactive-task"\n'
    'version = "1.0.0"\n'
    f'requires-python = "{python_version}"\n'
    "dependencies = [\n"
    f"{dep_lines}\n"
    "]\n"
  )


@contextlib.contextmanager
def pickle_defaults_by_value():
  """Register the client-side default machinery for by-value cloudpickling.

  Any state defined in ``ifed._defaults`` (ModelState / AgentState /
  RoundResult) or ``ifed.functional`` that is cloudpickled while this context
  is active is embedded by value, so the server engine — whose venv has
  only the task dependencies — can unpickle it without importing client
  transport or simulation code. Used both when packing the callbacks and when
  uploading each round's state.
  """
  import ifed.functional as _functional

  cloudpickle.register_pickle_by_value(_defaults)
  cloudpickle.register_pickle_by_value(_functional)
  try:
    yield
  finally:
    cloudpickle.unregister_pickle_by_value(_defaults)
    cloudpickle.unregister_pickle_by_value(_functional)


def build_server_plan(callbacks: dict, target: str, extra_requirements=()) -> str:
  """Pack callbacks.pkl + env/pyproject.toml into the server plan zip.

  The defaults module (and ifed.functional, whose AgentState users may
  annotate with) are registered for by-value pickling: the executor venv has
  no dependency on the SDK's client transport or simulation implementation.
  """
  with pickle_defaults_by_value():
    payload = cloudpickle.dumps(
      {name: callbacks[name] for name in CALLBACK_NAMES}, protocol=4
    )

  with zipfile.ZipFile(target, "w", compression=zipfile.ZIP_DEFLATED) as zf:
    zf.writestr("callbacks.pkl", payload)
    zf.writestr("env/pyproject.toml", _pyproject_source(extra_requirements))
  return target


_KOTLIN_TYPES = {
  "float16": "kotlin.Float",
  "bfloat16": "kotlin.Float",
  "float32": "kotlin.Float",
  "float64": "kotlin.Double",
  "int8": "kotlin.Int",
  "int16": "kotlin.Int",
  "int32": "kotlin.Int",
  "int64": "kotlin.Long",
  "uint8": "kotlin.Int",
  "categorical": "kotlin.Long",
  "string": "kotlin.String",
  "bool": "kotlin.Boolean",
}


def data_availability_from_config(config_json_path: str, overrides=None, min_count=0) -> list:
  """Derive the task's dataAvailability policies from the compiled
  config.json dataset schemas. Field matching is by name on the agent
  (AgentRuntime.resolveDatasets), so the type mapping is canonical-form only."""
  with open(config_json_path) as f:
    config = json.load(f)
  overrides = overrides or {}
  policies = []
  for name, dataset in config.get("datasets", {}).items():
    override = overrides.get(name, {})
    fields = {}
    for field in dataset.get("fields", []):
      scalar = _KOTLIN_TYPES.get(field.get("type", "float32"), "kotlin.Float")
      dims = field.get("shape") or []
      fields[field["name"]] = (
        f"kotlin.collections.List<{scalar}>" if dims else scalar
      )
    policies.append({
      "dataset": name,
      "version": override.get("version"),
      "minCount": override.get("minCount", min_count),
      "fields": fields,
      "slice": override.get("slice"),
    })
  return policies
