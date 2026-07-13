"""IFED client: one session, `compile` once, then `submit` tasks or `open` runs.

The client behaves like a Spark session — it decides at construction whether it
drives a *simulation* (a real local IFED stack it spins up) or a *server* (a
running deployment), then exposes the same surface either way::

    with ifed_client.Client(datasets="simulation.yaml") as client:   # simulation
        plan = client.compile(model, population="/hive", cardinality=2)
        for _ in range(rounds):
            result = plan.submit(state)      # ONE end-to-end task (iterationCount=1)
            state = my_local_step(result)    # optimizer/noise — outside IFED

    client = ifed_client.Client(server="http://host:15004")           # deployment

For a multi-round loop, ``open`` a :class:`Run` instead: ONE interactive task
whose iterations the caller drives one at a time. Because every round shares a
task id, agent-side assign-separation applies across the whole run::

    plan = client.compile(model)
    with plan.open(rounds=60, cardinality=8, separation=3) as run:
        state = None
        for _ in range(60):
            result = run.next(state)         # one federated iteration
            state = my_local_step(result)

The session exists to reuse the compilation across submits and runs. Mode is
chosen by ``server=``/``IFED_SERVER`` (→ server) vs. its absence (→ simulation,
which needs ``datasets=``).
"""

import os
import tempfile
import time
from pathlib import Path
from typing import Optional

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
from ifed_client._datasets import write_simulation_yaml
from ifed_client._http import DriverError, DriverHttp, sha256_file
from ifed_client._simulator import LocalSimulator

_INT_MAX = 2**31 - 1
_ANY_VERSION = {
  "min": {"major": 0, "minor": 0, "patch": 0},
  "max": {"major": _INT_MAX, "minor": _INT_MAX, "patch": _INT_MAX},
}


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
    server = server or os.environ.get("IFED_SERVER")
    self._simulation = server is None
    if self._simulation and datasets is None:
      raise DriverError(
        "simulation mode (no server=) needs datasets=… (an ifed simulation.yaml "
        "or spec); pass server=… to connect to a running deployment"
      )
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
    # Captured now, before any compile() runs: ifed_compiler chdirs into the
    # plan dir and never restores it, so Path.cwd() is unreliable later.
    self._start_dir = Path.cwd()
    self._sim: Optional[LocalSimulator] = None
    self._runs: list = []
    self._http: Optional[DriverHttp] = None if self._simulation else DriverHttp(
      server, token=token, timeout=timeout
    )

  def _driver(self, population: str, cardinality: Optional[int]) -> DriverHttp:
    """The driver endpoint; spins up the local simulator on first use."""
    if self._http is not None:
      return self._http
    work = Path(tempfile.mkdtemp(prefix="ifed-sim-"))
    sim_yaml = write_simulation_yaml(
      self._datasets, str(work / "simulation.yaml"),
      population=population, cardinality=self._agents or cardinality or 2,
    )
    self._sim = LocalSimulator(
      sim_yaml, jar=self._jar, work_dir=self._work_dir,
      start_dir=str(self._start_dir), log=self._log,
    ).start()
    self._http = DriverHttp(self._sim.endpoint, token=self._token, timeout=self._timeout)
    return self._http

  def compile(
    self,
    model,
    *,
    population: str = "/hive",
    cardinality: Optional[int] = None,
    iterations: int = 1,
    init=None,
    prepare=None,
    aggregate=None,
    finalize=None,
    requirements: Optional[dict] = None,
    dataset_policies: Optional[dict] = None,
    extra_requirements=(),
    poll_interval: float = 2.0,
    task_timeout: float = 3600.0,
  ) -> "CompiledPlan":
    """Compile the model + callbacks once and upload the plan artifacts.

    Args:
      model: An ``ifed.FunctionalModel`` or a path to a plan dir/file.
      population: Population URI agents subscribe to (e.g. ``/hive``).
      cardinality: Agent contributions required per task/iteration. May be
        omitted here and supplied per ``open``; ``submit`` requires it.
      iterations: Internal iterations per ``submit`` (normally 1 — one
        prepare → collect → aggregate → release cycle).
      init/prepare/aggregate/finalize: The four server callbacks, shipped
        cloudpickled; omitted ones default (FunctionalModel only).
      requirements: Agent requirements dict (cpuCount, memoryMb, gpu, ...).
      dataset_policies: Per-dataset dataAvailability overrides
        ``{name: {version, minCount, slice}}``.
      extra_requirements: Extra pip requirements for the executor's per-task venv.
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

    http = self._driver(population, cardinality)
    uploads = http.get_uploads(["server-plan.zip", "agent-plan.zip"])
    storage = uploads["storage"]
    server_upload = uploads["uploads"]["server-plan.zip"]
    agent_upload = uploads["uploads"]["agent-plan.zip"]
    http.upload_file(storage, server_upload["uploadUri"], server_zip)
    http.upload_file(storage, agent_upload["uploadUri"], agent_zip)

    return CompiledPlan(
      http,
      client=self,
      work_dir=work_dir,
      population=population,
      cardinality=cardinality,
      iterations=iterations,
      server_ref={"path": server_upload["path"], "checksum": sha256_file(server_zip)},
      agent_ref={"path": agent_upload["path"], "checksum": sha256_file(agent_zip)},
      config_json=config_json,
      requirements=requirements or {},
      dataset_policies=dataset_policies,
      result_cls=result_class_of(callbacks),
      poll_interval=poll_interval,
      task_timeout=task_timeout,
    )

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


class CompiledPlan:
  """A compiled, uploaded plan; ``submit`` runs one task, ``open`` starts a run."""

  def __init__(
    self, http, *, client, work_dir, population, cardinality, iterations, server_ref,
    agent_ref, config_json, requirements, dataset_policies, result_cls,
    poll_interval, task_timeout,
  ):
    self._http = http
    self._client = client
    self._work_dir = work_dir
    self._population = population
    self._cardinality = cardinality
    self._iterations = iterations
    self._server_ref = server_ref
    self._agent_ref = agent_ref
    self._config_json = config_json
    self._requirements = requirements
    self._dataset_policies = dataset_policies
    self._result_cls = result_cls
    self._poll_interval = poll_interval
    self._task_timeout = task_timeout
    self._count = 0

  def _task_spec(
    self, *, source_state, iteration_count, interactive, separation,
    round_input_timeout=None, cardinality=None, population=None,
  ) -> dict:
    spec = {
      "population": {
        "name": population or self._population,
        "cardinality": cardinality if cardinality is not None else self._cardinality,
        "version": _ANY_VERSION,
      },
      "computation": {
        "engine": {"type": "PYTORCH"},
        "workDir": "tasks",
        "serverPlan": self._server_ref,
        "agentPlan": self._agent_ref,
        "sourceState": source_state,
        "policy": {
          "dataAvailability": data_availability_from_config(
            self._config_json, self._dataset_policies
          ),
          "assignSeparation": {"iterationDelta": separation},
          "require": self._requirements,
        },
      },
      "iterationCount": iteration_count,
      "interactive": interactive,
    }
    if spec["population"]["cardinality"] is None:
      raise DriverError(
        "cardinality is required: pass it to compile() or to open()/submit()"
      )
    if round_input_timeout is not None:
      spec["roundInputTimeoutSeconds"] = round_input_timeout
    return spec

  def submit(self, state=None, *, timeout: Optional[float] = None):
    """Run one end-to-end federated task and return its released result.

    ``state`` becomes the task's ``sourceState`` (the initial server state fed
    to ``prepare``); ``state=None`` runs the compiled ``init`` instead. Blocks
    until the task finishes, then downloads and decodes the finalized result.
    """
    self._count += 1
    source_state = self._upload_state(state, f"source-{self._count}.state")
    task_spec = self._task_spec(
      source_state=source_state,
      iteration_count=self._iterations,
      interactive=False,
      separation=0,
    )
    status = self._http.json("POST", "/driver/v1/tasks", task_spec)
    return self._await_result(status["taskId"], timeout)

  def open(
    self,
    *,
    rounds: int,
    cardinality: Optional[int] = None,
    separation: int = 0,
    round_input_timeout: int = 3600,
    population: Optional[str] = None,
    poll_interval: Optional[float] = None,
    iteration_timeout: Optional[float] = None,
  ) -> "Run":
    """Create ONE interactive task and return a :class:`Run` over its rounds.

    Args:
      rounds: Iteration count — the run finishes by itself after this many
        ``next`` calls; use :meth:`Run.complete` to stop earlier.
      cardinality: Agent contributions per iteration (default: compile-time).
      separation: ``assignSeparation.iterationDelta`` — an agent that served
        iteration ``i`` is ineligible until ``i + separation + 1``. Because
        all rounds share this task, the policy spans the whole run.
      round_input_timeout: Seconds the platform waits for each round input
        before failing the task as abandoned.
      population: Population URI (default: compile-time).
      poll_interval / iteration_timeout: Client-side polling knobs per round
        (default: compile-time ``poll_interval`` / ``task_timeout``).
    """
    if rounds < 1:
      raise DriverError(f"rounds must be >= 1, got {rounds}")
    task_spec = self._task_spec(
      source_state=None,
      iteration_count=rounds,
      interactive=True,
      separation=separation,
      round_input_timeout=round_input_timeout,
      cardinality=cardinality,
      population=population,
    )
    status = self._http.json("POST", "/driver/v1/tasks", task_spec)
    run = Run(
      self._http,
      plan=self,
      task_id=status["taskId"],
      rounds=rounds,
      result_cls=self._result_cls,
      work_dir=self._work_dir,
      poll_interval=poll_interval if poll_interval is not None else self._poll_interval,
      iteration_timeout=iteration_timeout if iteration_timeout is not None else self._task_timeout,
    )
    self._client._register_run(run)
    return run

  def _upload_state(self, state, target: str):
    """Serialize + upload a state blob; returns its artifact reference (or None)."""
    if state is None:
      return None
    local = self._work_dir / target
    # Embed ifed_client._defaults / ifed.functional classes by value: the
    # executor venv has ifed-sdk but not ifed-client.
    with pickle_defaults_by_value():
      save_state_blob(state, str(local))
    uploads = self._http.get_uploads([target])
    info = uploads["uploads"][target]
    self._http.upload_file(uploads["storage"], info["uploadUri"], local)
    return {"path": info["path"], "checksum": sha256_file(local)}

  def _await_result(self, task_id: str, timeout: Optional[float]):
    deadline = time.monotonic() + (timeout if timeout is not None else self._task_timeout)
    while True:
      status = self._http.json("GET", f"/driver/v1/tasks/{task_id}")
      result = status.get("result")
      if result:
        ref = result["targetState"]
        local = self._work_dir / f"result-{self._count}.state"
        self._http.download_file(
          result["storage"], ref["path"], ref.get("checksum", ""), local
        )
        return load_state(str(local), self._result_cls)
      if status.get("error"):
        raise DriverError(f"task {task_id} failed: {status['error']}")
      if status.get("cancelled"):
        raise DriverError(f"task {task_id} was cancelled")
      if time.monotonic() > deadline:
        raise DriverError(f"task {task_id} did not finish within {self._task_timeout:.0f}s")
      time.sleep(self._poll_interval)


class Run:
  """One interactive task, driven a round at a time: each ``next(state)`` gates
  and returns one federated iteration.

  The run finishes by itself after ``rounds`` calls (the workflow's iteration
  loop ends); ``complete()`` stops it earlier and ``cancel()`` aborts it.
  Usable as a context manager: completes on clean exit, cancels on exception.
  """

  def __init__(self, http, *, plan, task_id, rounds, result_cls, work_dir,
               poll_interval, iteration_timeout):
    self._http = http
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

  def next(self, state=None, *, timeout: Optional[float] = None):
    """Run one federated iteration and return its finalized result.

    ``state`` becomes the iteration's round input (its ``sourceState``);
    ``state=None`` is only valid on the first round and makes the server run
    the compiled ``init`` callback instead. Blocks until the iteration's
    result is ready, then downloads and decodes it.
    """
    if self._finished:
      raise DriverError(f"run over task {self.task_id} is finished")
    iteration = self._next_iteration
    if iteration > self.rounds:
      raise DriverError(f"exceeded rounds={self.rounds}")
    if state is None:
      if iteration != 1:
        raise DriverError("state=None is only valid on the first round (init)")
      body = {"iteration": iteration, "path": "", "checksum": "", "useInit": True}
    else:
      ref = self._plan._upload_state(state, f"{self.task_id}-round-{iteration}.state")
      body = {
        "iteration": iteration,
        "path": ref["path"],
        "checksum": ref["checksum"],
        "useInit": False,
      }
    self._http.json("POST", f"/driver/v1/tasks/{self.task_id}/rounds", body)
    self._next_iteration += 1
    result = self._await_round(iteration, timeout)
    if iteration == self.rounds:
      # The workflow's own iteration loop has ended; the task is finishing.
      self._finish(unregister_only=True)
    return result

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
        return load_state(str(local), self.result_cls)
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
    self._plan._client._unregister_run(self)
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
