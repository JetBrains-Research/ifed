"""``submit_to_driver()``: validate, compile, upload, create — the order `ifed task run` uses.

Three deliberate divergences from the CLI:
- ``datasets=`` merges onto the inferred schemas; the CLI replaces them.
- an unresolvable dataset name raises; the CLI drops it silently.
- it echoes the resolved requirement and dataset lines; the CLI prints neither.
"""

import json
import os
import shutil
import tempfile
import warnings

from ifed.remote import _bundle, _spec
from ifed.remote._http import Driver, DriverError, upload
from ifed.remote._task import Session, Task

SERVER_PLAN_NAME = "server_plan.pt"
AGENT_PLAN_NAME = "agent_plan.pt"
STATE_NAME = "init_state.pt"

SERVERS = {
  "prod": "https://ifed.jbf.app",
  "stgn": "https://stgn.ifed.jbf.app",
}


def submit_to_driver(
  plan,
  store,
  *,
  iterations: int = 2,
  metrics=None,
  metrics_project=None,
  keep: bool = False,
):
  """Submit a federated task to a remote IFED driver and return a handle.

  ``iterations=0`` creates a client-driven task and returns a ``Session``, whose ``step()`` runs
  the iterations; anything higher is a managed task and returns a ``Task``.

  ``store.runtime_version`` defaults to ``"*"`` — any agent runtime. ``ifed task run`` pins the
  agent-build major instead; pass ``runtime_version="2.*"`` to reproduce that. The bridge ABI is
  the real compatibility axis and ``store.engine_version`` pins it automatically.
  """
  # A client-driven task supplies the state per iteration, and the driver rejects one up front.
  client_driven = iterations == 0
  require = _spec.requirements(
    cpu_count=store.cpu_count,
    memory_mb=store.memory_mb,
    disk_available_mb=store.disk_available_mb,
    gpu=store.gpu,
    gpu_memory_mb=store.gpu_memory_mb,
    sandbox_heap_mb=store.sandbox_heap_mb,
    platform=store.platform,
    arch=store.arch,
    gpu_name=store.gpu_name,
    runtime_version=store.runtime_version,
    engine_version=(
      store.engine_version if store.engine_version is not None else _auto_pin_engine_version()
    ),
  )
  print(f"requires: runtime_version={require.get('runtimeVersion')!r}, "
        f"engine_version={require.get('engineVersion')}")
  metrics_body = _spec.metrics_spec(metrics, metrics_project, plan.name)
  common = {
    "population": store.population,
    "cardinality": store.cardinality,
    "version": store.version,
    "runtime": _runtime(),
    "assign_separation": store.assign_delta,
    "require": require,
    "iterations": iterations,
    "metrics": metrics_body,
  }

  driver = Driver(resolve_server(store.server))
  print("Validating")
  # The plan is not compiled yet, so the dataset policies are not known here.
  driver.validate_task(_spec.task(
    server_plan=_spec.EMPTY_REF,
    agent_plan=_spec.EMPTY_REF,
    source_state=None if client_driven else _spec.EMPTY_REF,
    data_availability=[],
    **common,
  ))

  work_dir = tempfile.mkdtemp(prefix="ifed-submit-")
  task = None
  try:
    print("Compiling")
    compiled = _compile(plan, work_dir)
    with open(compiled.config_json, encoding="utf-8") as handle:
      inferred = _spec.dataset_fields(json.load(handle))
    policies = _spec.data_availability_policies(inferred, store.datasets)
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
      source_state=None if client_driven else refs[STATE_NAME],
      data_availability=policies,
      **common,
    ))
    kind = Session if client_driven else Task
    extra = {"source": refs[STATE_NAME]} if client_driven else {}
    task = kind(
      task_id=status["taskId"],
      driver=driver,
      work_dir=work_dir,
      prepare=plan.prepare,
      export=plan.export,
      name=plan.name,
      url=status.get("taskUrl"),
      metrics_url=status.get("metricsUrl"),
      keep=keep,
      **extra,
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
      "submit to a LocalDatastore to run the plan in this process."
    )
  if "://" not in server:
    raise ValueError(f"Unknown server '{server}': pass {sorted(SERVERS)} or a base URL.")
  return server


def _compile(plan, work_dir: str):
  from ifed.compiler import Compiler
  return Compiler(
    output_dir=os.path.join(work_dir, "build"),
    # a plan reads its own files with relative paths, so it compiles where input_dir points
    input_dir=plan.input_dir,
  ).compile(
    model=plan.model,
    # init() runs once per plan, here or wherever it was first read; the state goes up as the
    # plan wrote it, so params=None still means "the weights model.pt already carries"
    init_state=plan._initial,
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
  """Describe the agent runtime selected by the driver.

  The runtime ABI is the native agent bridge ABI, while server-plan compatibility
  remains internal to ``ifed_server_abi``.
  """
  from importlib.metadata import version as distribution_version
  import ifed_server_abi
  return {
    "abi": distribution_version("ifed-agent-abi"),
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
