"""Interactive-task client: Client / Task / IterationHandle.

Mirrors the ``ifed task`` vocabulary: a task runs on a population with a
cardinality, one federated iteration at a time, driven by the caller::

    client = ifed_client.Client("http://localhost:55004")
    task = client.create_task(model, population="/hive", cardinality=2, iterations=100)
    state = task.run_iteration(state)   # None on iteration 1 -> server runs init
    task.complete()

The task is created immediately; every iteration (including the first) is
gated on the round input this client submits. ``task.task_id`` is a real
driver task id — ``ifed task status <id>`` works on it.
"""

import tempfile
import time
from pathlib import Path
from typing import NamedTuple, Optional

from ifed_server import load_state, save_state_blob

from ifed_client._bundle import (
  build_agent_plan,
  build_server_plan,
  compile_model,
  data_availability_from_config,
  pickle_defaults_by_value,
  resolve_callbacks,
  result_class_of,
)
from ifed_client._http import DriverError, DriverHttp, sha256_file

_INT_MAX = 2**31 - 1
_ANY_VERSION = {
  "min": {"major": 0, "minor": 0, "patch": 0},
  "max": {"major": _INT_MAX, "minor": _INT_MAX, "patch": _INT_MAX},
}


class IterationTimeoutError(DriverError):
  """An iteration result did not become available in time."""


class TaskStatus(NamedTuple):
  """Thin view over the driver's FederatedTaskStatus."""
  task_id: str
  running: bool
  error: Optional[str]
  cancelled: bool
  progress: Optional[dict]
  errors: Optional[dict]
  task_url: Optional[str]


def _to_status(raw: dict) -> TaskStatus:
  finished = raw.get("result") is not None or raw.get("error") or raw.get("cancelled")
  return TaskStatus(
    task_id=raw["taskId"],
    running=not finished,
    error=raw.get("error"),
    cancelled=bool(raw.get("cancelled")),
    progress=raw.get("progress"),
    errors=raw.get("errors"),
    task_url=raw.get("taskUrl"),
  )


class Client:
  """Client of an IFED deployment's driver HTTP API."""

  def __init__(self, endpoint: str, token: Optional[str] = None, timeout: float = 120):
    self._http = DriverHttp(endpoint, token=token, timeout=timeout)

  def create_task(
    self,
    model,
    *,
    population: str,
    cardinality: int,
    iterations: int,
    init=None,
    prepare=None,
    aggregate=None,
    finalize=None,
    requirements: Optional[dict] = None,
    datasets: Optional[dict] = None,
    extra_requirements=(),
    round_input_timeout: int = 3600,
    assign_separation: int = 0,
    poll_interval: float = 2.0,
    iteration_timeout: float = 3600.0,
  ) -> "Task":
    """Compile the model, upload the plan artifacts, create an interactive task.

    Args:
      model: An ``ifed.FunctionalModel`` or a path to a plan dir/file.
      population: Population URI agents subscribe to (e.g. ``/hive``).
      cardinality: Agent contributions required per iteration.
      iterations: Upper bound on iterations; call :meth:`Task.complete` to
        finish earlier.
      init/prepare/aggregate/finalize: The four server callbacks, shipped
        cloudpickled. Omitted ones default to broadcast / gradient-sum /
        identity (FunctionalModel only, needs its params template).
      requirements: Agent requirements dict (cpuCount, memoryMb, gpu, ...).
      datasets: Per-dataset overrides ``{name: {version, minCount, slice}}``.
      extra_requirements: Additional pip requirements for the executor's
        per-task venv (must be in the deployment's package catalog).
      round_input_timeout: Seconds the platform waits for each round input.
      iteration_timeout: Seconds this client waits for an iteration result.
    """
    callbacks = resolve_callbacks(
      model, init=init, prepare=prepare, aggregate=aggregate, finalize=finalize
    )
    work_dir = Path(tempfile.mkdtemp(prefix="ifed-client-"))
    model_pt, config_json = compile_model(model, str(work_dir))
    agent_zip = build_agent_plan(model_pt, config_json, str(work_dir / "agent-plan.zip"))
    server_zip = build_server_plan(
      callbacks, str(work_dir / "server-plan.zip"), extra_requirements
    )

    uploads = self._http.get_uploads(["server-plan.zip", "agent-plan.zip"])
    storage = uploads["storage"]
    server_upload = uploads["uploads"]["server-plan.zip"]
    agent_upload = uploads["uploads"]["agent-plan.zip"]
    self._http.upload_file(storage, server_upload["uploadUri"], server_zip)
    self._http.upload_file(storage, agent_upload["uploadUri"], agent_zip)

    task_spec = {
      "population": {"name": population, "cardinality": cardinality, "version": _ANY_VERSION},
      "computation": {
        "engine": {"type": "PYTORCH"},
        "workDir": "tasks",
        "serverPlan": {"path": server_upload["path"], "checksum": sha256_file(server_zip)},
        "agentPlan": {"path": agent_upload["path"], "checksum": sha256_file(agent_zip)},
        "sourceState": None,
        "policy": {
          "dataAvailability": data_availability_from_config(config_json, datasets),
          "assignSeparation": {"iterationDelta": assign_separation},
          "require": requirements or {},
        },
      },
      "iterationCount": iterations,
      "interactive": True,
      "roundInputTimeoutSeconds": round_input_timeout,
    }
    status = self._http.json("POST", "/driver/v1/tasks", task_spec)
    return Task(
      self._http,
      task_id=status["taskId"],
      iterations=iterations,
      result_cls=result_class_of(callbacks),
      work_dir=work_dir,
      poll_interval=poll_interval,
      iteration_timeout=iteration_timeout,
    )

  def attach(self, task_id: str, result_cls: Optional[type] = None, **kwargs) -> "Task":
    """Re-attach to an existing interactive task (e.g. after a client restart).

    Iteration numbering resumes from ``next_iteration`` if given, else 1 —
    the platform ignores duplicate round inputs, but the caller is
    responsible for aligning the counter with the task's progress.
    """
    next_iteration = kwargs.pop("next_iteration", 1)
    task = Task(
      self._http,
      task_id=task_id,
      iterations=kwargs.pop("iterations", _INT_MAX),
      result_cls=result_cls,
      work_dir=Path(tempfile.mkdtemp(prefix="ifed-client-")),
      poll_interval=kwargs.pop("poll_interval", 2.0),
      iteration_timeout=kwargs.pop("iteration_timeout", 3600.0),
    )
    task._next_iteration = next_iteration
    if kwargs:
      raise TypeError(f"unexpected arguments: {sorted(kwargs)}")
    return task


class IterationHandle:
  """One submitted iteration: poll for its aggregated, finalized result."""

  def __init__(self, task: "Task", iteration: int):
    self._task = task
    self.iteration = iteration

  def status(self) -> TaskStatus:
    return self._task.status()

  def done(self) -> bool:
    info = self._task._round_info(self.iteration)
    return bool(info.get("ready"))

  def result(self, timeout: Optional[float] = None):
    """Block until the iteration's result is ready; download and decode it."""
    deadline = time.monotonic() + (
      timeout if timeout is not None else self._task.iteration_timeout
    )
    while True:
      info = self._task._round_info(self.iteration)
      if info.get("ready"):
        return self._task._fetch_result(self.iteration, info)
      status = self._task.status()
      if status.error:
        raise DriverError(f"task {self._task.task_id} failed: {status.error}")
      if status.cancelled:
        raise DriverError(f"task {self._task.task_id} was cancelled")
      if time.monotonic() > deadline:
        raise IterationTimeoutError(
          f"iteration {self.iteration} of task {self._task.task_id} not ready in time"
        )
      time.sleep(self._task.poll_interval)


class Task:
  """A running interactive task; drives iterations one at a time."""

  def __init__(self, http, *, task_id, iterations, result_cls, work_dir,
               poll_interval, iteration_timeout):
    self._http = http
    self.task_id = task_id
    self.iterations = iterations
    self.result_cls = result_cls
    self.poll_interval = poll_interval
    self.iteration_timeout = iteration_timeout
    self._work_dir = work_dir
    self._next_iteration = 1
    self._closed = False

  def __enter__(self):
    return self

  def __exit__(self, exc_type, exc, tb):
    if exc_type is None:
      self.complete()
    else:
      self.cancel()
    return False

  # -- iterations --------------------------------------------------------------

  def run_iteration(self, state=None):
    """Run one federated iteration and return the finalized result.

    ``state=None`` is only valid on the first iteration and makes the server
    run the pickled ``init`` callback for the round input.
    """
    return self.submit_iteration(state).result()

  def submit_iteration(self, state=None) -> IterationHandle:
    if self._closed:
      raise DriverError("task is closed")
    iteration = self._next_iteration
    if iteration > self.iterations:
      raise DriverError(f"exceeded iterations={self.iterations}")
    if state is None:
      if iteration != 1:
        raise DriverError("state=None is only valid on the first iteration (init)")
      body = {"iteration": iteration, "path": "", "checksum": "", "useInit": True}
    else:
      local = self._work_dir / f"round-{iteration}.state"
      # Embed any ifed_client._defaults / ifed.functional state classes by
      # value: the server engine's venv has ifed-sdk but not ifed-client, so a
      # by-reference blob would fail to unpickle there (works in-process only).
      with pickle_defaults_by_value():
        save_state_blob(state, str(local))
      target = f"round-{iteration}.state"
      uploads = self._http.get_uploads([target])
      upload = uploads["uploads"][target]
      self._http.upload_file(uploads["storage"], upload["uploadUri"], local)
      body = {
        "iteration": iteration,
        "path": upload["path"],
        "checksum": sha256_file(local),
        "useInit": False,
      }
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}/rounds", body)
    self._next_iteration += 1
    return IterationHandle(self, iteration)

  def _round_info(self, iteration: int) -> dict:
    return self._http.json("GET", f"/driver/v1/tasks/{self.task_id}/rounds/{iteration}")

  def _fetch_result(self, iteration: int, info: dict):
    ref = info["targetState"]
    local = self._work_dir / f"result-{iteration}.state"
    self._http.download_file(info["storage"], ref["path"], ref.get("checksum", ""), local)
    return load_state(str(local), self.result_cls)

  # -- lifecycle ---------------------------------------------------------------

  def status(self) -> TaskStatus:
    return _to_status(self._http.json("GET", f"/driver/v1/tasks/{self.task_id}"))

  def complete(self) -> None:
    """No more iterations are coming; the task finishes with the last state."""
    if self._closed:
      return
    self._closed = True
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}:complete", {})

  def cancel(self, force: bool = False) -> None:
    if self._closed:
      return
    self._closed = True
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}:cancel", {"force": force})
