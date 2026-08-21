"""``submit()``: validate, compile, upload, create — the order `ifed task run` uses.

Three deliberate divergences from the CLI:
- ``datasets=`` merges onto the inferred schemas; the CLI replaces them.
- an unresolvable dataset name raises; the CLI drops it silently.
- ``submit()`` echoes the resolved requirement and dataset lines; the CLI prints neither.
"""

import json
import os
import shutil
import tempfile
import warnings
from dataclasses import dataclass

from ifed.remote import _bundle, _spec
from ifed.remote._http import Driver, DriverError, upload
from ifed.remote._task import Task

SERVER_PLAN_NAME = "server_plan.pt"
AGENT_PLAN_NAME = "agent_plan.pt"
STATE_NAME = "init_state.pt"

PHASES = ("prepare", "aggregate", "finalize")

SERVERS = {
  "prod": "https://ifed.jbf.app",
  "stgn": "https://stgn.ifed.jbf.app",
}


def submit(
  *,
  model=None,
  init=None,
  prepare=None,
  aggregate=None,
  finalize=None,
  export=None,
  server="prod",
  population="/",
  cardinality=2,
  version=None,
  iterations=2,
  input=None,
  assign_separation=None,
  datasets=None,
  cpu_count=None,
  memory_mb=None,
  disk_available_mb=None,
  gpu=None,
  gpu_memory_mb=None,
  gpu_name=None,
  sandbox_heap_mb=None,
  platform=None,
  arch=None,
  engine_version=None,
  runtime_version="*",
  metrics=None,
  metrics_project=None,
  keep=False,
) -> Task:
  """Submit a managed federated task to a remote IFED driver and return a handle.

  ``runtime_version`` defaults to ``"*"`` — any agent runtime. ``ifed task run`` pins the
  agent-build major instead; pass ``runtime_version="2.*"`` to reproduce that. The bridge ABI is
  the real compatibility axis and ``engine_version`` pins it automatically.
  """
  if iterations < 1:
    raise ValueError(
      f"iterations must be at least 1, got {iterations}. Client-driven tasks (iterationCount = 0) "
      "are created and stepped through the driver HTTP API "
      "(POST /driver/v1/tasks{,/{id}/iterations})."
    )
  plan = _resolve_plan(model, init, prepare, aggregate, finalize, export)
  require = _spec.requirements(
    cpu_count=cpu_count,
    memory_mb=memory_mb,
    disk_available_mb=disk_available_mb,
    gpu=gpu,
    gpu_memory_mb=gpu_memory_mb,
    sandbox_heap_mb=sandbox_heap_mb,
    platform=platform,
    arch=arch,
    gpu_name=gpu_name,
    runtime_version=runtime_version,
    engine_version=engine_version if engine_version is not None else _auto_pin_engine_version(),
  )
  print(f"requires: runtime_version={require.get('runtimeVersion')!r}, "
        f"engine_version={require.get('engineVersion')}")
  metrics_body = _spec.metrics_spec(metrics, metrics_project, plan.model.__name__)
  common = {
    "population": population,
    "cardinality": cardinality,
    "version": version,
    "runtime": _runtime(),
    "assign_separation": assign_separation,
    "require": require,
    "iterations": iterations,
    "metrics": metrics_body,
  }

  _spec.validate_datasets(datasets)

  driver = Driver(resolve_server(server))
  print("Validating")
  # The plan is not compiled yet, so the dataset policies are not known here.
  driver.validate_task(_spec.task(
    server_plan=_spec.EMPTY_REF,
    agent_plan=_spec.EMPTY_REF,
    source_state=_spec.EMPTY_REF,
    data_availability=[],
    **common,
  ))

  work_dir = tempfile.mkdtemp(prefix="ifed-submit-")
  task = None
  try:
    print("Compiling")
    compiled = _compile(plan, work_dir, input)
    with open(compiled.config_json, encoding="utf-8") as handle:
      inferred = _spec.dataset_fields(json.load(handle))
    policies = _spec.data_availability_policies(inferred, datasets)
    for policy in policies:
      print(f"dataset {policy['dataset']}: minCount={policy['minCount']}, "
            f"{len(policy['fields'])} fields")

    server_plan = _bundle.server_bundle(compiled.server_dir, os.path.join(work_dir, SERVER_PLAN_NAME))
    agent_plan = _bundle.agent_bundle(
      compiled.model_pt, compiled.config_json, os.path.join(work_dir, AGENT_PLAN_NAME)
    )
    print("Uploading")
    refs = _upload(driver, {
      SERVER_PLAN_NAME: server_plan,
      AGENT_PLAN_NAME: agent_plan,
      STATE_NAME: compiled.init_state,
    })

    status = driver.create_task(_spec.task(
      server_plan=refs[SERVER_PLAN_NAME],
      agent_plan=refs[AGENT_PLAN_NAME],
      source_state=refs[STATE_NAME],
      data_availability=policies,
      **common,
    ))
    task = Task(
      task_id=status["taskId"],
      driver=driver,
      work_dir=work_dir,
      prepare=plan.prepare,
      export=plan.export,
      name=plan.model.__name__,
      url=status.get("taskUrl"),
      metrics_url=status.get("metricsUrl"),
      keep=keep,
    )
  finally:
    if keep:
      print(f"Scratch kept at {work_dir}")
    elif task is None:
      shutil.rmtree(work_dir, ignore_errors=True)

  print(f"Task created: {task.task_id}")
  if task.url:
    print(task.url)
  return task


def resolve_server(server: str) -> str:
  """The CLI's aliases; anything with a scheme is used as given."""
  if server in SERVERS:
    return SERVERS[server]
  if server == "simulation":
    raise ValueError(
      "'simulation' runs a local stack and is only supported by 'ifed task run'; "
      "use ifed.player.play() to rehearse a plan from Python."
    )
  if "://" not in server:
    raise ValueError(f"Unknown server '{server}': pass {sorted(SERVERS)} or a base URL.")
  return server


@dataclass(frozen=True)
class _Plan:
  model: object
  init: object
  prepare: object
  aggregate: object
  finalize: object
  export: object
  assets_dir: str


def _resolve_plan(model, init, prepare, aggregate, finalize, export) -> _Plan:
  if model is None:
    raise ValueError("submit() needs model=<FederatedModel subclass>.")
  plan = _Plan(
    model=model, init=init, prepare=prepare, aggregate=aggregate, finalize=finalize,
    export=export, assets_dir=os.getcwd(),
  )
  missing = [name for name in PHASES if getattr(plan, name) is None]
  if missing:
    raise ValueError(
      f"A remote task always needs a server plan, and {missing} are missing. A plan defines "
      f"all of {list(PHASES)} or none of them."
    )
  if plan.init is None:
    raise ValueError(
      "init= is required: PyTorch's serverComputesInitialState is false, so the initial server "
      "state is computed at compile time and uploaded as sourceState."
    )
  return plan


def _compile(plan: _Plan, work_dir: str, seed_dir):
  from ifed.compiler import Compiler
  return Compiler(
    output_dir=os.path.join(work_dir, "build"),
    assets_dir=plan.assets_dir,
    seed_dir=seed_dir,
  ).compile(
    model=plan.model,
    init=plan.init,
    prepare=plan.prepare,
    aggregate=plan.aggregate,
    finalize=plan.finalize,
  )


def _upload(driver: Driver, files: dict) -> dict:
  names = list(files)
  response = driver.uploads(names)
  storage = response["storage"]
  targets = response.get("uploads") or {}
  refs = {}
  for name in names:
    target = targets.get(name)
    if target is None:
      raise DriverError(
        f"The driver returned no upload slot for '{name}': asked for {names}, got "
        f"{sorted(targets)}."
      )
    refs[name] = {
      "path": target["path"],
      "checksum": upload(storage, files[name], target["uploadUri"]),
    }
  return refs


def _runtime() -> dict:
  """Python is the venv, so the runtime envelope is read here rather than probed."""
  import ifed_server_abi
  return {
    "abi": ifed_server_abi.abi_tag(),
    "python": ifed_server_abi.python_tag(),
    "torch": ifed_server_abi.torch_tag(),
  }


def _auto_pin_engine_version():
  """Major is the ABI compatibility axis, the same pin the CLI reads from agent-abi-version.txt."""
  from importlib.metadata import PackageNotFoundError, version as distribution_version
  try:
    abi = distribution_version("ifed-agent-abi")
  except PackageNotFoundError:
    warnings.warn(
      "ifed-agent-abi is not installed; sending no engineVersion pin. Pass engine_version= "
      "if the driver rejects the task.",
      stacklevel=3,
    )
    return None
  return [f"{abi.split('.')[0]}.*"]
