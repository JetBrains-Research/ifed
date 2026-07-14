"""IFED task client for deployments and local simulation.

Compile a PyTorch model with :mod:`ifed.pytorch`, describe its native task
values with :class:`ifed.Task`, then register it through :class:`Client`.
Interactive task registration is inert; :meth:`Run.iterate` explicitly starts
one federated iteration. Without ``server=`` or ``IFED_SERVER``, a client starts
a local simulation from ``simulation.yaml`` in its starting directory.
"""

import os
import tempfile
import time
from pathlib import Path
from typing import Optional

from ifed_server import load_state, save_state_blob

from ifed._bundle import pickle_defaults_by_value
from ifed._datasets import write_simulation_yaml
from ifed._http import DriverError, DriverHttp, sha256_file
from ifed._simulator import LocalSimulator
from ifed.task import Task, _UNSET, driver_task_spec


class IterationTimeoutError(DriverError):
  """An iteration result did not become available in time."""


class Client:
  """A federated-compute session over an IFED deployment or a local simulation."""

  def __init__(
    self,
    server: Optional[str] = None,
    *,
    datasets=None,
    agents: Optional[int] = None,
    token: Optional[str] = None,
    timeout: float = 120,
    jar: Optional[str] = None,
    work_dir: Optional[str] = None,
    log=None,
  ):
    # Capture this before compilation so it anchors simulation.yaml discovery
    # even when callers invoke lower-level compiler APIs directly.
    self._start_dir = Path.cwd()
    server = server or os.environ.get("IFED_SERVER")
    self._simulation = server is None
    self._simulation_yaml: Optional[str] = None
    if self._simulation and datasets is None:
      simulation_yaml = self._start_dir / "simulation.yaml"
      if not simulation_yaml.is_file():
        raise DriverError(
          "simulation mode (no server= or IFED_SERVER) needs a simulation.yaml in "
          f"{self._start_dir} or an explicit datasets=… spec; pass server=… to connect "
          "to a running deployment"
        )
      datasets = str(simulation_yaml)
      self._simulation_yaml = datasets
    if not self._simulation and datasets is not None:
      raise DriverError(
        "datasets=… is only for simulation; in server mode the agents hold their own data"
      )
    if not self._simulation and agents is not None:
      raise DriverError(
        "agents=… is only for simulation; in server mode the deployment owns its agents"
      )
    self._datasets = datasets
    self._agents = agents
    self._token = token
    self._timeout = timeout
    self._jar = jar
    self._work_dir = work_dir
    self._log = log
    self._sim: Optional[LocalSimulator] = None
    self._runs: list = []
    self._uploaded_plans: dict[int, tuple[dict, dict]] = {}
    self._state_count = 0
    self._poll_interval = 2.0
    self._result_timeout = 3600.0
    self._http: Optional[DriverHttp] = None if self._simulation else DriverHttp(
      server, token=token, timeout=timeout
    )

  def _driver(self, population: str, cardinality: Optional[int]) -> DriverHttp:
    """The driver endpoint; spins up the local simulator on first use."""
    if self._http is not None:
      return self._http
    if self._simulation_yaml is None:
      work = Path(tempfile.mkdtemp(prefix="ifed-sim-"))
      sim_yaml = write_simulation_yaml(
        self._datasets, str(work / "simulation.yaml"),
        population=population, cardinality=self._agents or cardinality or 2,
      )
    else:
      sim_yaml = self._simulation_yaml
    self._sim = LocalSimulator(
      sim_yaml, jar=self._jar, work_dir=self._work_dir,
      start_dir=str(self._start_dir), log=self._log,
    ).start()
    self._http = DriverHttp(self._sim.endpoint, token=self._token, timeout=self._timeout)
    return self._http

  def _upload_plan(self, plan, population) -> tuple[DriverHttp, dict, dict]:
    """Upload a compiled plan once per client, returning artifact references."""
    http = self._driver(population.name, population.cardinality)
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
    if self._http is None:
      raise DriverError("no driver is available for state upload")
    work_dir = Path(plan.work_dir)
    local = work_dir / target
    with pickle_defaults_by_value():
      save_state_blob(state, str(local))
    uploads = self._http.get_uploads([target])
    info = uploads["uploads"][target]
    self._http.upload_file(uploads["storage"], info["uploadUri"], local)
    return {"path": info["path"], "checksum": sha256_file(local)}

  def create_task(self, task: Task):
    """Register a declarative task without executing an interactive round."""
    if not isinstance(task, Task):
      raise TypeError("task must be an ifed.Task")
    http, server_plan, agent_plan = self._upload_plan(task.plan, task.population)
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
        task, server_plan=server_plan, agent_plan=agent_plan, source_state=source_state
      ),
    )
    if not task.interactive:
      return Execution(
        http,
        client=self,
        plan=task.plan,
        task_id=status["taskId"],
        result_cls=task.plan.result_cls,
      )
    run = Run(
      http,
      client=self,
      plan=task.plan,
      task_id=status["taskId"],
      rounds=task.iterations,
      result_cls=task.plan.result_cls,
      work_dir=task.plan.work_dir,
      poll_interval=self._poll_interval,
      iteration_timeout=self._result_timeout,
    )
    self._register_run(run)
    return run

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
      if status.get("error"):
        raise DriverError(f"task {task_id} failed: {status['error']}")
      if status.get("cancelled"):
        raise DriverError(f"task {task_id} was cancelled")
      if time.monotonic() > deadline:
        raise IterationTimeoutError(f"task {task_id} did not finish within the requested timeout")
      time.sleep(self._poll_interval)

  def _register_run(self, run: "Run") -> None:
    self._runs.append(run)

  def _unregister_run(self, run: "Run") -> None:
    if run in self._runs:
      self._runs.remove(run)

  def close(self) -> None:
    for run in list(self._runs):
      try:
        if run.iterations_run > 0:
          run.complete()
        else:
          run.cancel()
      except Exception:
        pass  # sweeping must never mask the close
    self._runs.clear()
    if self._sim is not None:
      self._sim.close()
      self._sim = None

  def __enter__(self) -> "Client":
    return self

  def __exit__(self, *exc) -> bool:
    self.close()
    return False


class Execution:
  """A registered non-interactive task whose finalized state can be awaited."""

  def __init__(self, http, *, client, plan, task_id, result_cls):
    self._http = http
    self._client = client
    self._plan = plan
    self.task_id = task_id
    self.result_cls = result_cls

  def result(self, timeout: Optional[float] = None):
    return self._client._await_task_result(
      self._http, self._plan, self.task_id, self.result_cls, timeout
    )

  def status(self) -> dict:
    return self._http.json("GET", f"/driver/v1/tasks/{self.task_id}")

  def cancel(self, force: bool = False) -> None:
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}:cancel", {"force": force})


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

  The run finishes by itself after ``rounds`` calls (the workflow's iteration
  loop ends); ``complete()`` stops it earlier and ``cancel()`` aborts it.
  Usable as a context manager: completes on clean exit, cancels on exception.
  """

  def __init__(self, http, *, client, plan, task_id, rounds, result_cls, work_dir,
               poll_interval, iteration_timeout):
    self._http = http
    self._client = client
    self._plan = plan
    self.task_id = task_id
    self.rounds = rounds
    self.result_cls = result_cls
    self.poll_interval = poll_interval
    self.iteration_timeout = iteration_timeout
    self._work_dir = work_dir
    self._next_iteration = 1
    self._finished = False

  @property
  def iterations_run(self) -> int:
    return self._next_iteration - 1

  def iterate(self, server_state=_UNSET) -> RoundHandle:
    """Start one iteration using the plan initializer or caller-owned state."""
    if self._finished:
      raise DriverError(f"run over task {self.task_id} is finished")
    iteration = self._next_iteration
    if iteration > self.rounds:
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
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}/rounds", body)
    self._next_iteration += 1
    return RoundHandle(self, iteration)

  def _await_round(self, iteration: int, timeout: Optional[float]):
    deadline = time.monotonic() + (
      timeout if timeout is not None else self.iteration_timeout
    )
    while True:
      info = self._http.json("GET", f"/driver/v1/tasks/{self.task_id}/rounds/{iteration}")
      if info.get("ready"):
        ref = info["targetState"]
        local = self._work_dir / f"{self.task_id}-result-{iteration}.state"
        self._http.download_file(info["storage"], ref["path"], ref.get("checksum", ""), local)
        result = load_state(str(local), self.result_cls)
        if iteration == self.rounds:
          self._finish(unregister_only=True)
        return result
      status = self.status()
      if status.get("error"):
        self._finish(unregister_only=True)
        raise DriverError(f"task {self.task_id} failed: {status['error']}")
      if status.get("cancelled"):
        self._finish(unregister_only=True)
        raise DriverError(f"task {self.task_id} was cancelled")
      if time.monotonic() > deadline:
        # The run stays open: the round may still finish, and complete()/
        # cancel() (or the Client.close() sweep) remain available.
        raise IterationTimeoutError(
          f"iteration {iteration} of task {self.task_id} not ready in time"
        )
      time.sleep(self.poll_interval)

  def status(self) -> dict:
    """The driver's raw FederatedTaskStatus for this run's task."""
    return self._http.json("GET", f"/driver/v1/tasks/{self.task_id}")

  def complete(self) -> None:
    """No more rounds are coming; the task finishes with the last state."""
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
    self._client._unregister_run(self)
    if unregister_only:
      return
    verb = ":cancel" if cancel else ":complete"
    body = {"force": force} if cancel else {}
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}{verb}", body)

  def __enter__(self) -> "Run":
    return self

  def __exit__(self, exc_type, exc, tb) -> bool:
    if exc_type is None:
      self.complete()
    else:
      self.cancel()
    return False
