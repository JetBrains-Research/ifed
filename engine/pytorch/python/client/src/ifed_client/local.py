"""LocalClient — the interactive-task surface over an in-process pipeline.

Runs the same code paths as a deployment, minus the services: the model is
really compiled (``ifed_compiler``), the four callbacks really round-trip
through cloudpickle and execute via ``ifed_server.run_phase`` in pickled-plan
mode, and agents really train through the native libtorch bridge
(``ifed_agent``). Use it to debug a task before pointing at a live stack.
"""

import json
import os
import tempfile
import zipfile
from typing import Optional

import cloudpickle

from ifed_server import load_state, run_phase, save_state_blob

from ifed_client._bundle import (
  build_server_plan,
  compile_model,
  resolve_callbacks,
  result_class_of,
)
from ifed_client._http import DriverError


class LocalClient:
  """Same ``create_task`` surface as :class:`ifed_client.Client`, in-process.

  Args:
    datasets: One dict per simulated agent: ``{dataset_name: [records]}``,
      records being ``{field: value}`` rows (the ``ifed_player`` shape).
    device: Agent training device; auto-detected when None.
  """

  def __init__(self, datasets, device: Optional[str] = None):
    if not datasets:
      raise ValueError("LocalClient needs at least one agent dataset dict")
    self._agent_data = list(datasets)
    self._device = device

  def create_task(
    self,
    model,
    *,
    population: str = "/local",
    cardinality: Optional[int] = None,
    iterations: int = 1000,
    init=None,
    prepare=None,
    aggregate=None,
    finalize=None,
    **_ignored,
  ) -> "LocalTask":
    if cardinality is not None and cardinality != len(self._agent_data):
      raise ValueError(
        f"cardinality={cardinality} but LocalClient simulates {len(self._agent_data)} agents"
      )
    callbacks = resolve_callbacks(
      model, init=init, prepare=prepare, aggregate=aggregate, finalize=finalize
    )
    work_dir = tempfile.mkdtemp(prefix="ifed-local-")
    model_pt, config_json = compile_model(model, work_dir)

    # Ship the callbacks exactly like the remote path (zip -> extract -> pkl),
    # so pickling problems surface locally.
    server_zip = build_server_plan(callbacks, os.path.join(work_dir, "server-plan.zip"))
    server_dir = os.path.join(work_dir, "server-plan")
    with zipfile.ZipFile(server_zip) as zf:
      zf.extract("callbacks.pkl", server_dir)

    from ifed_agent import detect_device
    from ifed_player import _materialize_agent, _read_dataset_meta

    meta_map = _read_dataset_meta(config_json)
    agent_dirs = []
    for index, agent_data in enumerate(self._agent_data):
      agent_dir = os.path.join(work_dir, "datasets", str(index))
      _materialize_agent(agent_data, agent_dir, meta_map=meta_map)
      agent_dirs.append(agent_dir)

    return LocalTask(
      work_dir=work_dir,
      model_pt=model_pt,
      config_json=config_json,
      server_dir=server_dir,
      agent_dirs=agent_dirs,
      device=self._device or detect_device(),
      iterations=iterations,
      result_cls=result_class_of(callbacks),
    )


class LocalTask:
  """Interactive task simulated in-process; same surface as :class:`Task`."""

  task_id = "local"

  def __init__(self, *, work_dir, model_pt, config_json, server_dir, agent_dirs,
               device, iterations, result_cls):
    self._work_dir = work_dir
    self._model_pt = model_pt
    self._config_json = config_json
    self._server_dir = server_dir
    self._agent_dirs = agent_dirs
    self._device = device
    self.iterations = iterations
    self.result_cls = result_cls
    self._next_iteration = 1
    self._closed = False

  def __enter__(self):
    return self

  def __exit__(self, exc_type, exc, tb):
    self._closed = True
    return False

  def run_iteration(self, state=None):
    return self.submit_iteration(state).result()

  def submit_iteration(self, state=None) -> "_LocalIterationHandle":
    if self._closed:
      raise DriverError("task is closed")
    iteration = self._next_iteration
    if iteration > self.iterations:
      raise DriverError(f"exceeded iterations={self.iterations}")

    server_state = os.path.join(self._work_dir, "server_state.pt")
    if state is None:
      if iteration != 1:
        raise DriverError("state=None is only valid on the first iteration (init)")
      run_phase("init", self._server_dir, json.dumps({"server_state_path": server_state}))
    else:
      save_state_blob(state, server_state)

    agent_state = os.path.join(self._work_dir, "agent_state.pt")
    inter_state = os.path.join(self._work_dir, "inter_state.pt")
    aggr_state = os.path.join(self._work_dir, "aggr_state.pt")
    run_phase("prepare", self._server_dir, json.dumps({
      "server_state_path": server_state,
      "agent_state_path": agent_state,
      "inter_state_path": inter_state,
    }))

    from ifed_agent import train as agent_train

    agent_results = []
    for index, dataset_dir in enumerate(self._agent_dirs):
      result_path = os.path.join(self._work_dir, f"agent_result_{index}.pt")
      agent_train(
        model_path=self._model_pt,
        config_path=self._config_json,
        input_state_path=agent_state,
        dataset_dir=dataset_dir,
        output_state_path=result_path,
        device=self._device,
      )
      agent_results.append(result_path)

    run_phase("aggregate", self._server_dir, json.dumps({
      "agent_state_paths": agent_results,
      "aggr_state_path": aggr_state,
    }))
    run_phase("finalize", self._server_dir, json.dumps({
      "aggr_state_path": aggr_state,
      "inter_state_path": inter_state,
      "server_state_path": server_state,
    }))

    result = load_state(server_state, self.result_cls)
    result = cloudpickle.loads(cloudpickle.dumps(result, protocol=4))
    self._next_iteration += 1
    return _LocalIterationHandle(iteration, result)

  def status(self):
    from ifed_client.client import TaskStatus

    return TaskStatus(
      task_id=self.task_id, running=not self._closed, error=None,
      cancelled=False, progress=None, errors=None, task_url=None,
    )

  def complete(self) -> None:
    self._closed = True

  def cancel(self, force: bool = False) -> None:
    self._closed = True


class _LocalIterationHandle:
  def __init__(self, iteration: int, result):
    self.iteration = iteration
    self._result = result

  def done(self) -> bool:
    return True

  def result(self, timeout: Optional[float] = None):
    return self._result
