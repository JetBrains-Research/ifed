"""IFED client: one session, `compile` once, `submit` an end-to-end task per call.

The client behaves like a Spark session — it decides at construction whether it
drives a *simulation* (a real local IFED stack it spins up) or a *server* (a
running deployment), then exposes the same surface either way::

    with ifed_client.Client(datasets="simulation.yaml") as client:   # simulation
        plan = client.compile(model, population="/hive", cardinality=2)
        for _ in range(rounds):
            result = plan.submit(state)      # ONE end-to-end task (iterationCount=1)
            state = my_local_step(result)    # optimizer/noise — outside IFED

    client = ifed_client.Client(server="http://host:15004")           # deployment

There is no internal round/step: each ``submit`` is a standalone federated task
(prepare → collect → aggregate → release). The session exists to reuse the
compilation across submits. Mode is chosen by ``server=``/``IFED_SERVER`` (→
server) vs. its absence (→ simulation, which needs ``datasets=``).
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


class Client:
  """A federated-compute session over an IFED deployment or a local simulation."""

  def __init__(
    self,
    server: Optional[str] = None,
    *,
    datasets=None,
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
    self._datasets = datasets
    self._token = token
    self._timeout = timeout
    self._jar = jar
    self._work_dir = work_dir
    self._log = log
    # Captured now, before any compile() runs: ifed_compiler chdirs into the
    # plan dir and never restores it, so Path.cwd() is unreliable later.
    self._start_dir = Path.cwd()
    self._sim: Optional[LocalSimulator] = None
    self._http: Optional[DriverHttp] = None if self._simulation else DriverHttp(
      server, token=token, timeout=timeout
    )

  def _driver(self, population: str, cardinality: int) -> DriverHttp:
    """The driver endpoint; spins up the local simulator on first use."""
    if self._http is not None:
      return self._http
    work = Path(tempfile.mkdtemp(prefix="ifed-sim-"))
    sim_yaml = write_simulation_yaml(
      self._datasets, str(work / "simulation.yaml"),
      population=population, cardinality=cardinality,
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
    cardinality: int,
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
      cardinality: Agent contributions required per submitted task.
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

  def close(self) -> None:
    if self._sim is not None:
      self._sim.close()
      self._sim = None

  def __enter__(self) -> "Client":
    return self

  def __exit__(self, *exc) -> bool:
    self.close()
    return False


class CompiledPlan:
  """A compiled, uploaded plan; ``submit`` runs one end-to-end task per call."""

  def __init__(
    self, http, *, work_dir, population, cardinality, iterations, server_ref,
    agent_ref, config_json, requirements, dataset_policies, result_cls,
    poll_interval, task_timeout,
  ):
    self._http = http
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

  def submit(self, state=None, *, timeout: Optional[float] = None):
    """Run one end-to-end federated task and return its released result.

    ``state`` becomes the task's ``sourceState`` (the initial server state fed
    to ``prepare``); ``state=None`` runs the compiled ``init`` instead. Blocks
    until the task finishes, then downloads and decodes the finalized result.
    """
    self._count += 1
    source_state = self._upload_source_state(state)
    task_spec = {
      "population": {
        "name": self._population,
        "cardinality": self._cardinality,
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
          "assignSeparation": {"iterationDelta": 0},
          "require": self._requirements,
        },
      },
      "iterationCount": self._iterations,
      "interactive": False,
    }
    status = self._http.json("POST", "/driver/v1/tasks", task_spec)
    return self._await_result(status["taskId"], timeout)

  def _upload_source_state(self, state):
    if state is None:
      return None
    local = self._work_dir / f"source-{self._count}.state"
    # Embed ifed_client._defaults / ifed.functional classes by value: the
    # executor venv has ifed-sdk but not ifed-client.
    with pickle_defaults_by_value():
      save_state_blob(state, str(local))
    target = f"source-{self._count}.state"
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
