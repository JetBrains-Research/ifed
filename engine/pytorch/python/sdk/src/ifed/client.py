"""IFED task client for deployments and local simulation.

Compile a PyTorch model with :mod:`ifed.pytorch`, describe its native task
values with :class:`ifed.Task`, then register it through :class:`Client`.
Interactive task registration is inert; :meth:`Run.iterate` explicitly starts
one federated iteration.

A :class:`Client` targets an existing endpoint only — ``server=`` or the
``IFED_SERVER`` environment variable is required. It never discovers or launches
a simulation; use :class:`ifed.Simulation` for that. ``close()`` releases the
transport only and never settles tasks.
"""

import os
import time
import uuid
from pathlib import Path
from typing import Optional

from ifed_server import load_state, save_state_blob

from ifed._bundle import pickle_defaults_by_value
from ifed._endpoint import normalize_endpoint
from ifed._http import DriverError, DriverHttp, DriverHttpError, sha256_file
from ifed._reporting import active_reporter
from ifed.errors import (
  ConfigurationError,
  IdleDeadlineExceededError,
  ReporterUnavailableError,
  RoundInProgressError,
  RoundResultExpiredError,
)
from ifed.task import Task, _UNSET, driver_task_spec


class IterationTimeoutError(DriverError):
  """An iteration result did not become available in time."""


class Client:
  """A federated-compute session over an IFED deployment or a local simulation."""

  def __init__(
    self,
    server: Optional[str] = None,
    *,
    token: Optional[str] = None,
    timeout: float = 120,
  ):
    server = server or os.environ.get("IFED_SERVER")
    if not server:
      raise ConfigurationError(
        "ifed.Client requires an endpoint: pass server=… or set IFED_SERVER. "
        "Client never launches a simulation — use ifed.Simulation(...) for that."
      )
    # Fast local guard under `ifed run`: an endpoint conflicting with the runner's target is
    # rejected here (the runner's task-create-intent NACK is the authoritative backstop).
    if os.environ.get("IFED_RUN_ACTIVE"):
      owned = os.environ.get("IFED_SERVER")
      if owned and normalize_endpoint(server) != normalize_endpoint(owned):
        raise ConfigurationError(
          f"server={server} conflicts with the endpoint the active `ifed run` owns ({owned})"
        )
    self._endpoint = server
    self._token = token
    self._timeout = timeout
    self._http: DriverHttp = DriverHttp(server, token=token, timeout=timeout)
    self._uploaded_plans: dict[int, tuple[dict, dict]] = {}
    self._state_count = 0
    self._poll_interval = 2.0
    self._result_timeout = 3600.0
    # Task ids created by this client, so a wrapping ifed.Simulation can settle
    # unfinished work at context exit independently of client closure.
    self._created_task_ids: list[str] = []
    self._closed = False

  @property
  def endpoint(self) -> str:
    return self._endpoint

  def _upload_plan(self, plan) -> tuple[DriverHttp, dict, dict]:
    """Upload a compiled plan once per client, returning artifact references."""
    http = self._http
    cached = self._uploaded_plans.get(id(plan))
    if cached is not None:
      return http, *cached
    uploads = http.get_uploads(["server-plan.zip", "agent-plan.zip"])
    storage = uploads["storage"]
    server_upload = uploads["uploads"]["server-plan.zip"]
    agent_upload = uploads["uploads"]["agent-plan.zip"]
    http.upload_file(storage, server_upload["uploadUri"], plan.server_plan)
    http.upload_file(storage, agent_upload["uploadUri"], plan.agent_plan)
    server_ref = {"path": server_upload["path"], "checksum": sha256_file(plan.server_plan)}
    agent_ref = {"path": agent_upload["path"], "checksum": sha256_file(plan.agent_plan)}
    self._uploaded_plans[id(plan)] = (server_ref, agent_ref)
    return http, server_ref, agent_ref

  def _upload_state(self, plan, state, target: str) -> dict:
    """Serialize and upload an explicit server state artifact."""
    work_dir = Path(plan.work_dir)
    local = work_dir / target
    with pickle_defaults_by_value():
      save_state_blob(state, str(local))
    uploads = self._http.get_uploads([target])
    info = uploads["uploads"][target]
    self._http.upload_file(uploads["storage"], info["uploadUri"], local)
    return {"path": info["path"], "checksum": sha256_file(local)}

  def create_task(self, task: Task):
    """Register a declarative task without executing an interactive round.

    The task id is generated client-side and sent to the driver, so a retried
    create is idempotent (the driver dedupes on the id).
    """
    if not isinstance(task, Task):
      raise TypeError("task must be an ifed.Task")
    task_id = f"task-{uuid.uuid4().hex}"
    reporter = active_reporter()

    # Under `ifed run`: register intent before creating the task so the runner owns it.
    if reporter is not None:
      intent = reporter.send_event(
        "task-create-intent",
        {"taskId": task_id, "endpoint": normalize_endpoint(self._endpoint), "interactive": task.interactive},
      )
      if intent.get("type") == "nack":
        if intent.get("reason") == "endpoint-mismatch":
          raise ConfigurationError(
            f"this client targets {self._endpoint}, which conflicts with the endpoint the "
            "active `ifed run` owns"
          )
        raise ReporterUnavailableError(f"task-create-intent rejected: {intent.get('reason')}")

    http, server_plan, agent_plan = self._upload_plan(task.plan)
    source_state = None
    if not task.interactive and task.initial_state is not _UNSET:
      self._state_count += 1
      source_state = self._upload_state(
        task.plan, task.initial_state, f"source-{self._state_count}.state"
      )
    status = http.json(
      "POST",
      "/driver/v1/tasks",
      driver_task_spec(
        task, server_plan=server_plan, agent_plan=agent_plan,
        source_state=source_state, task_id=task_id,
      ),
    )
    # The driver echoes the id it used (our client id in 4.0+, or its own).
    task_id = (status or {}).get("taskId") or task_id
    self._created_task_ids.append(task_id)

    # Confirm creation to the runner; if this fails, the task escaped ownership —
    # attempt to cancel it and surface the loss.
    if reporter is not None:
      try:
        created = reporter.send_event("task-created", {"taskId": task_id})
        if created.get("type") != "ack":
          raise ReporterUnavailableError(f"task-created rejected: {created.get('reason')}")
      except ReporterUnavailableError:
        try:
          http.json("POST", f"/driver/v1/tasks/{task_id}:cancel", {"force": False})
        except Exception:
          pass
        raise ReporterUnavailableError(
          f"reporting failed after creating task {task_id}; attempted compensating cancellation"
        )
    self._reporter = reporter
    if not task.interactive:
      return Execution(
        http,
        client=self,
        plan=task.plan,
        task_id=task_id,
        result_cls=task.plan.result_cls,
        reporter=reporter,
      )
    return Run(
      http,
      client=self,
      plan=task.plan,
      task_id=task_id,
      rounds=task.iterations,
      result_cls=task.plan.result_cls,
      work_dir=task.plan.work_dir,
      poll_interval=self._poll_interval,
      iteration_timeout=self._result_timeout,
      reporter=reporter,
    )

  def _await_task_result(self, http, plan, task_id: str, result_cls, timeout: Optional[float]):
    deadline = time.monotonic() + (timeout if timeout is not None else self._result_timeout)
    while True:
      status = http.json("GET", f"/driver/v1/tasks/{task_id}")
      result = status.get("result")
      if result:
        ref = result["targetState"]
        local = Path(plan.work_dir) / f"{task_id}-result.state"
        http.download_file(result["storage"], ref["path"], ref.get("checksum", ""), local)
        return load_state(str(local), result_cls)
      if status.get("state") == "IDLE_DEADLINE_EXCEEDED":
        raise IdleDeadlineExceededError(
          f"task {task_id} exceeded its idle deadline waiting for round input"
        )
      if status.get("error"):
        raise DriverError(f"task {task_id} failed: {status['error']}")
      if status.get("cancelled"):
        raise DriverError(f"task {task_id} was cancelled")
      if time.monotonic() > deadline:
        raise IterationTimeoutError(f"task {task_id} did not finish within the requested timeout")
      time.sleep(self._poll_interval)

  def close(self) -> None:
    """Release the transport only. Never settles tasks — a task's lifecycle is
    owned by its :class:`Run`/:class:`Execution`, or by a wrapping simulation."""
    self._closed = True

  def __enter__(self) -> "Client":
    return self

  def __exit__(self, *exc) -> bool:
    self.close()
    return False


class Execution:
  """A registered non-interactive task whose finalized state can be awaited."""

  def __init__(self, http, *, client, plan, task_id, result_cls, reporter=None):
    self._http = http
    self._client = client
    self._plan = plan
    self.task_id = task_id
    self.result_cls = result_cls
    self._reporter = reporter

  def result(self, timeout: Optional[float] = None):
    return self._client._await_task_result(
      self._http, self._plan, self.task_id, self.result_cls, timeout
    )

  def status(self) -> dict:
    return self._http.json("GET", f"/driver/v1/tasks/{self.task_id}")

  def cancel(self, force: bool = False) -> None:
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}:cancel", {"force": force})
    if self._reporter is not None:
      self._reporter.send_event("task-cancelled", {"taskId": self.task_id})


class RoundHandle:
  """One submitted interactive iteration, recoverable by task and iteration."""

  def __init__(self, run: "Run", iteration: int):
    self._run = run
    self.task_id = run.task_id
    self.iteration = iteration

  def result(self, timeout: Optional[float] = None):
    return self._run._await_round(self.iteration, timeout)

  def status(self) -> dict:
    return self._run._http.json(
      "GET", f"/driver/v1/tasks/{self.task_id}/rounds/{self.iteration}"
    )


class Run:
  """One interactive task, driven by explicit :meth:`iterate` calls.

  Only one round may be outstanding at a time: after :meth:`iterate`, its
  :class:`RoundHandle` must be finalized with ``result()`` before the next
  ``iterate()`` (otherwise :class:`RoundInProgressError`). A bounded run
  (``rounds`` set) finishes on its own after the last round; an unbounded run
  (``rounds is None``) is finished with :meth:`complete`. Usable as a context
  manager: completes on clean exit, cancels on exception.
  """

  def __init__(self, http, *, client, plan, task_id, rounds, result_cls, work_dir,
               poll_interval, iteration_timeout, reporter=None):
    self._http = http
    self._client = client
    self._plan = plan
    self.task_id = task_id
    self.rounds = rounds  # positive int, or None for unbounded
    self.result_cls = result_cls
    self.poll_interval = poll_interval
    self.iteration_timeout = iteration_timeout
    self._work_dir = Path(work_dir)
    self._next_iteration = 1
    self._outstanding: Optional[int] = None  # a submitted, not-yet-finalized round
    self._finished = False
    self._reporter = reporter

  @property
  def iterations_run(self) -> int:
    return self._next_iteration - 1

  def iterate(self, server_state=_UNSET) -> RoundHandle:
    """Start one iteration using the plan initializer or caller-owned state."""
    if self._finished:
      raise DriverError(f"run over task {self.task_id} is finished")
    if self._outstanding is not None:
      raise RoundInProgressError(
        f"round {self._outstanding} of task {self.task_id} is still in progress; "
        "finalize its result() before iterating again"
      )
    iteration = self._next_iteration
    if self.rounds is not None and iteration > self.rounds:
      raise DriverError(f"exceeded rounds={self.rounds}")
    if server_state is _UNSET:
      if iteration != 1:
        raise DriverError("omitting server_state is only valid on the first round (init)")
      body = {"iteration": iteration, "path": "", "checksum": "", "useInit": True}
    else:
      ref = self._client._upload_state(
        self._plan, server_state, f"{self.task_id}-round-{iteration}.state"
      )
      body = {
        "iteration": iteration,
        "path": ref["path"],
        "checksum": ref["checksum"],
        "useInit": False,
      }
    try:
      self._http.json("POST", f"/driver/v1/tasks/{self.task_id}/rounds", body)
    except DriverHttpError as e:
      if e.status == 409 and e.code == "ROUND_IN_PROGRESS":
        raise RoundInProgressError(str(e)) from None
      try:
        status = self.status()
      except DriverHttpError:
        status = None
      if status is not None and status.get("state") == "IDLE_DEADLINE_EXCEEDED":
        self._finish(unregister_only=True)
        raise IdleDeadlineExceededError(
          f"task {self.task_id} exceeded its idle deadline waiting for round input"
        ) from None
      raise
    self._outstanding = iteration
    self._next_iteration += 1
    if self._reporter is not None:
      self._reporter.send_event(
        "round-submitted", {"taskId": self.task_id, "round": iteration},
        operation_id=f"{self.task_id}:round:{iteration}",
      )
    return RoundHandle(self, iteration)

  def _await_round(self, iteration: int, timeout: Optional[float]):
    deadline = time.monotonic() + (
      timeout if timeout is not None else self.iteration_timeout
    )
    while True:
      try:
        info = self._http.json("GET", f"/driver/v1/tasks/{self.task_id}/rounds/{iteration}")
      except DriverHttpError as e:
        if e.status == 410:
          self._outstanding = None
          raise RoundResultExpiredError(
            f"result of round {iteration} of task {self.task_id} has expired"
          ) from None
        raise
      if info.get("ready"):
        ref = info["targetState"]
        local = self._work_dir / f"{self.task_id}-result-{iteration}.state"
        self._http.download_file(info["storage"], ref["path"], ref.get("checksum", ""), local)
        result = load_state(str(local), self.result_cls)
        if self._outstanding == iteration:
          self._outstanding = None
        if self._reporter is not None:
          self._reporter.send_event(
            "round-ready", {"taskId": self.task_id, "round": iteration},
            operation_id=f"{self.task_id}:round-ready:{iteration}",
          )
        if self.rounds is not None and iteration == self.rounds:
          self._finish()
        return result
      status = self.status()
      if status.get("state") == "IDLE_DEADLINE_EXCEEDED":
        self._finish(unregister_only=True)
        raise IdleDeadlineExceededError(
          f"task {self.task_id} exceeded its idle deadline waiting for round input"
        )
      if status.get("error"):
        self._finish(unregister_only=True)
        raise DriverError(f"task {self.task_id} failed: {status['error']}")
      if status.get("cancelled"):
        self._finish(unregister_only=True)
        raise DriverError(f"task {self.task_id} was cancelled")
      if time.monotonic() > deadline:
        # The run stays open and the round stays outstanding: it may still finish,
        # and result() can be retried on the same handle.
        raise IterationTimeoutError(
          f"iteration {iteration} of task {self.task_id} not ready in time"
        )
      time.sleep(self.poll_interval)

  def status(self) -> dict:
    """The driver's raw FederatedTaskStatus for this run's task."""
    return self._http.json("GET", f"/driver/v1/tasks/{self.task_id}")

  def complete(self) -> None:
    """No more rounds are coming; the task finishes with the last state. Idempotent;
    the driver drains an accepted in-flight round before completing."""
    if self._finished:
      return
    self._finish()

  def cancel(self, force: bool = False) -> None:
    if self._finished:
      return
    self._finish(cancel=True, force=force)

  def _finish(self, *, cancel: bool = False, force: bool = False,
              unregister_only: bool = False) -> None:
    self._finished = True
    if unregister_only:
      try:
        self._client._created_task_ids.remove(self.task_id)
      except ValueError:
        pass
      return
    verb = ":cancel" if cancel else ":complete"
    body = {"force": force} if cancel else {}
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}{verb}", body)
    if self._reporter is not None:
      event = "task-cancelled" if cancel else "task-completed"
      self._reporter.send_event(event, {"taskId": self.task_id})
    try:
      self._client._created_task_ids.remove(self.task_id)
    except ValueError:
      pass

  def __enter__(self) -> "Run":
    return self

  def __exit__(self, exc_type, exc, tb) -> bool:
    if exc_type is None:
      self.complete()
    else:
      self.cancel()
    return False
