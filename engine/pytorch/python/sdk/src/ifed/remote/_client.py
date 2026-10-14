"""Remote task submission: validate, compile, upload, create."""

import json
import logging
import os
import shutil
import tempfile
import urllib.parse
import warnings

from ifed._progress import ProgressMode, progress_for
from ifed.remote import _bundle, _spec
from ifed.remote._http import Driver, DriverError, upload
from ifed.remote._task import Session, Task

SERVER_PLAN_NAME = "server_plan.pt"
AGENT_PLAN_NAME = "agent_plan.pt"
STATE_NAME = "init_state.pt"
_LOG = logging.getLogger(__name__)

def submit_to_driver(
  plan,
  store,
  *,
  iterations: int = 2,
  attach_to=None,
  metrics=None,
  metrics_project=None,
  keep: bool = False,
  cancel_on_exit: bool = True,
  progress: ProgressMode = "auto",
):
  """Submit a federated task to a remote IFED driver and return a handle.

  ``iterations=0`` creates a client-driven task and returns a ``Session``, whose ``step()`` runs
  the iterations; anything higher is a managed task and returns a ``Task``.

  ``store.runtime_version`` defaults to ``"*"`` — any agent runtime.
  ``store.engine_version`` pins the compatible agent bridge ABI automatically.
  """
  progress = progress_for(progress, title=plan.name)
  with progress.operation(handoff=True):
    client_driven = iterations == 0
    if attach_to is not None:
      return attach_to_driver(plan, store, attach_to, client_driven=client_driven,
                              keep=keep, cancel_on_exit=cancel_on_exit, progress=progress)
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
      gpu_device=store.gpu_device,
      runtime_version=store.runtime_version,
      engine_version=(
        store.engine_version if store.engine_version is not None else _auto_pin_engine_version()
      ),
    )
    _LOG.debug("Requirements: %s", require)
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
    progress.update("Validating")
    # The plan is not compiled yet, so the dataset policies are not known here.
    try:
      driver.validate_task(_spec.task(
        server_plan=_spec.EMPTY_REF,
        agent_plan=_spec.EMPTY_REF,
        source_state=_spec.EMPTY_REF,
        data_availability=[],
        **common,
      ))
    except BaseException:
      progress.update("Validation failed", finished=True)
      raise

    work_dir = tempfile.mkdtemp(prefix="ifed-submit-")
    task_id = None
    try:
      if keep:
        _LOG.info("Scratch kept at %s", work_dir)
      progress.update("Compiling")
      compiled = _compile(plan, work_dir)
      with open(compiled.config_json, encoding="utf-8") as handle:
        config = json.load(handle)
      from ifed.compiler.device_compatibility import validate
      validate(config, store.gpu_device or ("cpu" if store.gpu is False else "gpu"))
      inferred = _spec.dataset_fields(config)
      policies = _spec.data_availability_policies(inferred, store.datasets)
      for policy in policies:
        _LOG.debug("Dataset policy: %s", policy)

      server_plan = _bundle.server_bundle(compiled.server_dir, os.path.join(work_dir, SERVER_PLAN_NAME))
      agent_plan = _bundle.agent_bundle(
        compiled.model_pt, compiled.config_json, os.path.join(work_dir, AGENT_PLAN_NAME)
      )
      progress.update("Uploading")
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
      task_id = status["taskId"]
      kind = Session if client_driven else Task
      extra = {"source": refs[STATE_NAME], "initial_state": plan._initial} if client_driven else {}
      task = kind(
        task_id=task_id,
        driver=driver,
        work_dir=work_dir,
        prepare=plan.prepare,
        url=status.get("taskUrl"),
        metrics_url=status.get("metricsUrl"),
        keep=keep,
        cancel_on_exit=cancel_on_exit,
        progress=progress,
        **extra,
      )
      progress.update("Ready for an iteration" if client_driven else "Submitted")
      return task
    except BaseException as error:
      progress.update("Submission interrupted" if isinstance(error, KeyboardInterrupt) else "Submission failed",
                      finished=True)
      if task_id is not None:
        error.task_id = task_id
        error.server = store.server
        if hasattr(error, "add_note"):
          opener = "session" if client_driven else "submit"
          error.add_note(
            f"Remote task {task_id!r} was created on {store.server!r}.\n"
            f"Resume with ifed.{opener}(plan, datastore, attach_to={task_id!r}) "
            "using the same plan and server."
          )
      if not keep:
        shutil.rmtree(work_dir, ignore_errors=True)
      raise


def resolve_server(server: str) -> str:
  """Validate and normalize an HTTP(S) server base URL."""
  if server == "simulation":
    raise ValueError(
      "'simulation' runs a local stack and is only supported by 'ifed task run'; "
      "submit to a LocalDatastore to run the plan in this process."
    )
  try:
    url = urllib.parse.urlsplit(server)
    valid = (all(ord(c) > 32 and ord(c) != 127 and not c.isspace() for c in server) and
             "?" not in server and "#" not in server and
             url.scheme in ("http", "https") and
             url.hostname is not None and (url.port is None or 1 <= url.port <= 65535) and url.username is None and
             url.password is None and not url.query and not url.fragment)
  except (AttributeError, TypeError, ValueError):
    valid = False
  if not valid:
    raise ValueError("Invalid server URL: pass an http:// or https:// base URL.")
  return server.rstrip("/")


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


def attach_to_driver(plan, store, task_id, *, client_driven, keep=False, cancel_on_exit=True,
                     progress: ProgressMode = "auto"):
  """Restore a remote handle using the supplied local plan."""
  progress = progress_for(progress, title=task_id)
  with progress.operation(handoff=True):
    progress.update("Attaching")
    work_dir = None
    try:
      driver = Driver(resolve_server(store.server))
      snapshot = driver.attachment(task_id)
      if snapshot["engine"]["type"] != _spec.ENGINE_TYPE:
        raise ValueError(f"task {task_id} is not a PyTorch task")
      if (snapshot["iterationCount"] == 0) != client_driven:
        expected = "session()" if snapshot["iterationCount"] == 0 else "submit()"
        raise ValueError(f"task {task_id} must be opened with {expected}")
      work_dir = tempfile.mkdtemp(prefix="ifed-attach-")
      options = dict(task_id=task_id, driver=driver, work_dir=work_dir, prepare=plan.prepare,
                     keep=keep, cancel_on_exit=cancel_on_exit, progress=progress)
      if client_driven:
        if snapshot.get("currentStatePath") is None or snapshot.get("currentState") is None:
          raise ValueError(f"task {task_id} has no saved initial or successful state to restore")
        source = {"path": snapshot["currentStatePath"], "checksum": snapshot["currentState"]["checksum"]}
        handle = Session(source=source, initial_state=None, **options)
        if snapshot.get("iteration") is None:
          handle._initial_state = handle._decode({
            "storage": snapshot["storage"], "targetState": snapshot["currentState"],
          })
        handle._restore(snapshot)
      else:
        handle = Task(**options)
        progress.update("Attached; ready to wait")
      return handle
    except BaseException:
      progress.update("Attachment failed", finished=True)
      if work_dir is not None and not keep:
        shutil.rmtree(work_dir, ignore_errors=True)
      raise
