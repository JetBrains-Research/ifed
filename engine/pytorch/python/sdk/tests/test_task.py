"""Plan, the two datastores, and the dispatch of submit()/session() — validated before anything runs."""

import dataclasses
import os
from concurrent.futures import Future
from threading import Event, Thread
from typing import NamedTuple, Optional

import pytest

from ifed.task import (
  BuiltInDataset, FederatedDataset, FederatedDatastore, LocalDatastore, LocalSession, LocalTask,
  ParquetDataset, Plan, _agent_data, session, submit,
)


def _plan_fields(**overrides) -> dict:
  fields = {name: (lambda *a: None) for name in ("init", "prepare", "aggregate", "finalize")}
  fields["model"] = type("Model", (), {})
  fields.update(overrides)
  return fields


def _plan(**overrides) -> Plan:
  return Plan(**_plan_fields(**overrides))


# --- Plan: the code ---

def test_plan_is_frozen():
  plan = _plan()
  with pytest.raises(dataclasses.FrozenInstanceError):
    plan.model = None


def test_plan_rejects_an_unknown_field():
  with pytest.raises(TypeError):
    _plan(finalise=lambda *a: None)


def test_plan_takes_the_model_first_positionally():
  fields = _plan_fields()
  plan = Plan(fields["model"], fields["init"], fields["prepare"], fields["aggregate"],
              fields["finalize"])
  assert plan.model is fields["model"]


def test_plan_requires_a_model():
  with pytest.raises(ValueError, match="model"):
    _plan(model=None)


def test_plan_names_the_missing_callbacks():
  with pytest.raises(ValueError) as excinfo:
    Plan(model=_plan_fields()["model"], init=lambda *a: None)
  message = str(excinfo.value)
  assert "prepare" in message and "aggregate" in message and "finalize" in message


def test_plan_name_is_the_model_class_name():
  assert _plan().name == "Model"


def test_plan_input_dir_defaults_to_none():
  plan = _plan()
  assert plan.input_dir is None


# --- Plan.init_state: init() run once ---

class _State(NamedTuple):
  """A state naming its weights itself, so nothing in the SDK knows where they live."""

  model_params: Optional[dict]
  round: int


def _counting_init():
  """An init that hands back a different state every call, and says where each one ran."""
  calls = []

  def init():
    calls.append(os.getcwd())
    return _State(model_params=None, round=len(calls))

  init.calls = calls
  return init


def test_init_state_runs_init_once_and_keeps_what_it_returned():
  init = _counting_init()
  plan = _plan(init=init)
  first = plan.init_state
  assert plan.init_state is first
  assert len(init.calls) == 1


def test_init_state_runs_init_where_the_input_dir_points(tmp_path):
  init = _counting_init()
  here = os.getcwd()
  _plan(init=init, input_dir=str(tmp_path)).init_state
  assert os.path.realpath(init.calls[0]) == os.path.realpath(str(tmp_path))
  assert os.getcwd() == here


def test_init_state_stays_put_without_an_input_dir():
  init = _counting_init()
  _plan(init=init).init_state
  assert init.calls == [os.getcwd()]


def test_init_state_leaves_a_state_that_names_its_own_weight_field_alone():
  init = _counting_init()
  plan = _plan(init=init)
  # nothing here can know that model_params is where the weights go, so nothing is filled in
  assert plan.init_state is plan._initial
  assert plan.init_state == _State(model_params=None, round=1)


def test_a_second_plan_over_the_same_init_draws_its_own_state():
  init = _counting_init()
  assert _plan(init=init).init_state.round == 1
  assert _plan(init=init).init_state.round == 2


def test_replacing_a_field_drops_the_state_the_plan_had_run():
  init = _counting_init()
  plan = _plan(init=init)
  assert plan.init_state.round == 1
  assert dataclasses.replace(plan, input_dir=None).init_state.round == 2


# --- FederatedDatastore: the agents and what they must hold ---

def test_federated_datastore_defaults_match_the_driver_defaults():
  store = FederatedDatastore(server="https://ifed.example.org")
  assert (store.server, store.population, store.cardinality) == ("https://ifed.example.org", "/", 1)
  assert store.assign_delta == 0
  assert store.runtime_version == "*"
  assert store.datasets is None


def test_federated_datastore_requires_a_server_url():
  with pytest.raises(TypeError, match="server"):
    FederatedDatastore()
  with pytest.raises(ValueError, match="server URL"):
    FederatedDatastore(server="prod")
  assert FederatedDatastore(server="https://ifed.example.org/base/").server == "https://ifed.example.org/base"


def test_federated_datastore_is_frozen():
  store = FederatedDatastore(server="https://ifed.example.org")
  with pytest.raises(dataclasses.FrozenInstanceError):
    store.cardinality = 5


def test_federated_datastore_takes_no_positional_arguments():
  with pytest.raises(TypeError):
    FederatedDatastore("https://ifed.example.org")


def test_federated_datastore_rejects_a_cardinality_below_one():
  with pytest.raises(ValueError, match="cardinality"):
    FederatedDatastore(server="https://ifed.example.org", cardinality=0)


def test_federated_datastore_rejects_a_negative_assignment_separation():
  with pytest.raises(ValueError, match="assign_delta"):
    FederatedDatastore(server="https://ifed.example.org", assign_delta=-1)


def test_federated_datastore_validates_its_datasets():
  with pytest.raises(ValueError, match="minCount"):
    FederatedDatastore(server="https://ifed.example.org", datasets=[FederatedDataset(name="Iris", min_count=-1)])


def test_federated_datastore_carries_the_agent_requirements():
  store = FederatedDatastore(server="https://ifed.example.org", gpu=True, memory_mb=4096, platform="linux")
  assert (store.gpu, store.memory_mb, store.platform) == (True, 4096, "linux")


# --- LocalDatastore: parquet files on this machine ---

def test_local_datastore_defaults_to_no_datasets_and_one_agent():
  store = LocalDatastore()
  assert store.datasets == []
  assert store.agents() == [{}]


def test_local_datastore_makes_one_agent_per_file_of_a_dataset():
  store = LocalDatastore(datasets=[
    ParquetDataset("Iris", "a.parquet"), ParquetDataset("Iris", "b.parquet"),
  ])
  assert store.agents() == [{"Iris": "a.parquet"}, {"Iris": "b.parquet"}]


def test_local_datastore_gives_each_agent_one_file_of_every_dataset():
  store = LocalDatastore(datasets=[
    ParquetDataset("Iris", "a.parquet"), ParquetDataset("Pairs", "p.parquet"),
    ParquetDataset("Iris", "b.parquet"), ParquetDataset("Pairs", "q.parquet"),
  ])
  assert store.agents() == [
    {"Iris": "a.parquet", "Pairs": "p.parquet"},
    {"Iris": "b.parquet", "Pairs": "q.parquet"},
  ]


def test_local_datastore_rejects_a_different_file_count_per_dataset():
  with pytest.raises(ValueError, match="ambiguous"):
    LocalDatastore(datasets=[
      ParquetDataset("Iris", "a.parquet"), ParquetDataset("Iris", "b.parquet"),
      ParquetDataset("Pairs", "p.parquet"),
    ])


def test_parquet_dataset_requires_a_path():
  with pytest.raises(ValueError, match="path"):
    ParquetDataset("Iris", "")


def test_parquet_dataset_rejects_a_transform_that_is_not_callable():
  with pytest.raises(TypeError, match="transform="):
    ParquetDataset("Iris", "a.parquet", transform="drop the nulls")


def test_parquet_dataset_without_a_transform_holds_a_plain_path():
  store = LocalDatastore(datasets=[ParquetDataset("Iris", "a.parquet")])
  assert store.agents() == [{"Iris": "a.parquet"}]


def test_agent_data_carries_the_transform_next_to_an_absolute_path(tmp_path):
  parquet = tmp_path / "iris.parquet"
  parquet.write_bytes(b"")
  transform = lambda table: table
  store = LocalDatastore(datasets=[
    ParquetDataset("Iris", os.path.relpath(parquet), transform=transform),
  ])
  source = _agent_data(store)[0]["Iris"]
  assert os.fspath(source) == str(parquet)
  assert source.transform is transform


# --- BuiltInDataset: rows written in the script ---

def test_built_in_dataset_makes_one_agent_per_row_list():
  rows = [{"text": "good", "label": 1}]
  store = LocalDatastore(datasets=[
    BuiltInDataset("Reviews", rows), BuiltInDataset("Reviews", rows),
  ])
  assert store.agents() == [{"Reviews": rows}, {"Reviews": rows}]


def test_built_in_dataset_requires_rows():
  with pytest.raises(ValueError, match="rows"):
    BuiltInDataset("Reviews", [])


def test_built_in_dataset_rejects_a_row_that_is_not_a_dict():
  with pytest.raises(TypeError, match="row 1"):
    BuiltInDataset("Reviews", [{"label": 1}, ("label", 1)])


def test_agent_data_holds_a_parquet_path_and_rows_side_by_side(tmp_path):
  parquet = tmp_path / "iris.parquet"
  parquet.write_bytes(b"")
  rows = [{"text": "good", "label": 1}]
  store = LocalDatastore(datasets=[
    ParquetDataset("Iris", str(parquet)), BuiltInDataset("Reviews", rows),
  ])
  assert _agent_data(store) == [{"Iris": str(parquet), "Reviews": rows}]


def test_agent_data_checks_only_the_parquets(tmp_path):
  store = LocalDatastore(datasets=[BuiltInDataset("Reviews", [{"label": 1}])])
  assert _agent_data(store) == [{"Reviews": [{"label": 1}]}]
  with pytest.raises(FileNotFoundError, match="no parquet"):
    _agent_data(LocalDatastore(datasets=[ParquetDataset("Iris", str(tmp_path / "gone"))]))


# --- submit(): dispatch on the datastore, and the arguments each side accepts ---

def test_submit_rejects_something_that_is_not_a_plan():
  with pytest.raises(TypeError, match="Plan"):
    submit(_plan_fields()["model"], LocalDatastore())


def test_submit_rejects_an_unknown_datastore():
  with pytest.raises(TypeError, match="FederatedDatastore"):
    submit(_plan(), "iris.parquet")


def test_submit_rejects_iterations_below_one():
  with pytest.raises(ValueError, match="iterations"):
    submit(_plan(), LocalDatastore(), iterations=0)


@pytest.mark.parametrize("driver_only", ["metrics", "metrics_project"])
def test_submit_rejects_driver_settings_on_a_local_datastore(driver_only):
  with pytest.raises(ValueError, match=driver_only):
    submit(_plan(), LocalDatastore(), **{driver_only: "prometheus"})


def test_submit_to_a_local_datastore_returns_a_task_without_running_anything():
  task = submit(_plan(), LocalDatastore(datasets=[ParquetDataset("Iris", "iris.parquet")]))
  assert isinstance(task, LocalTask)
  assert task.work_dir is None


# --- LocalTask: the same handle shape as a remote Task ---

def test_local_task_reports_a_missing_parquet_before_compiling(tmp_path):
  missing = str(tmp_path / "absent.parquet")
  task = submit(_plan(), LocalDatastore(datasets=[ParquetDataset("Iris", missing)]))
  with pytest.raises(FileNotFoundError, match="Iris"):
    task.wait()
  assert task.work_dir is None


def test_local_task_cannot_be_cancelled():
  task = submit(_plan(), LocalDatastore())
  with pytest.raises(ValueError, match="cancel"):
    task.cancel()


def test_local_task_close_before_a_run_removes_nothing():
  task = submit(_plan(), LocalDatastore())
  task.close()
  assert task.work_dir is None


def test_local_task_is_a_context_manager():
  with submit(_plan(), LocalDatastore()) as task:
    assert isinstance(task, LocalTask)


# --- LocalTask's scratch dir and one-shot run, with the player itself stubbed out ---

@pytest.fixture
def fake_player(monkeypatch, tmp_path):
  """Records the play_plan() calls and returns a sentinel state, so no plan is compiled."""
  import ifed.player

  calls = []

  def play_plan(plan, **kwargs):
    calls.append(kwargs)
    return "state"

  monkeypatch.setattr(ifed.player, "play_plan", play_plan)
  parquet = tmp_path / "iris.parquet"
  parquet.write_bytes(b"")
  return calls, LocalDatastore(datasets=[ParquetDataset("Iris", str(parquet))] * 3)


def test_local_run_gives_the_player_one_agent_per_file(fake_player):
  calls, store = fake_player
  submit(_plan(), store, iterations=4).wait()
  assert len(calls[0]["agents"]) == 3
  assert calls[0]["iterations"] == 4
  assert list(calls[0]["agents"][0]) == ["Iris"]


@pytest.mark.parametrize("caller", ["build_collect", "build_evaluate", "build_train", None])
def test_submit_defaults_to_one_iteration_without_constructing_the_model(
  fake_player, caller,
):
  calls, store = fake_player

  def unexpected_init(self):
    raise AssertionError("choosing iterations constructed the model")

  attributes = {"_ifed_caller": caller, "__init__": unexpected_init}
  submit(_plan(model=type("Model", (), attributes)), store).wait()
  assert calls[0]["iterations"] == 1


def test_an_explicit_iteration_count_beats_the_default(fake_player):
  calls, store = fake_player
  submit(_plan(), store, iterations=3).wait()
  assert calls[0]["iterations"] == 3


def test_local_run_happens_once_however_often_it_is_asked_for(fake_player):
  calls, store = fake_player
  task = submit(_plan(), store)
  task.wait()
  assert task.result() == "state"
  assert task.wait().result() == "state"
  assert len(calls) == 1


@pytest.mark.parametrize("cancel_on_exit", [True, False])
def test_local_task_close_removes_the_scratch_dir(fake_player, cancel_on_exit):
  calls, store = fake_player
  task = submit(_plan(), store, cancel_on_exit=cancel_on_exit)
  task.wait()
  scratch = task.work_dir
  assert os.path.isdir(scratch)
  task.close()
  assert not os.path.exists(scratch)


def test_local_task_keep_preserves_the_scratch_dir(fake_player):
  import shutil

  calls, store = fake_player
  task = submit(_plan(), store, keep=True)
  task.wait()
  task.close()
  assert os.path.isdir(task.work_dir)
  shutil.rmtree(task.work_dir, ignore_errors=True)


# --- session(): the same dispatch, one iteration per step() ---

def test_session_rejects_something_that_is_not_a_plan():
  with pytest.raises(TypeError, match="Plan"):
    session(_plan_fields()["model"], LocalDatastore())


def test_session_rejects_an_unknown_datastore():
  with pytest.raises(TypeError, match="FederatedDatastore"):
    session(_plan(), "iris.parquet")


@pytest.mark.parametrize("driver_only", ["metrics", "metrics_project"])
def test_session_rejects_driver_settings_on_a_local_datastore(driver_only):
  with pytest.raises(ValueError, match=driver_only):
    session(_plan(), LocalDatastore(), **{driver_only: "prometheus"})


def test_session_on_a_local_datastore_returns_a_local_session_without_running_anything():
  handle = session(_plan(), LocalDatastore(datasets=[ParquetDataset("Iris", "iris.parquet")]))
  assert isinstance(handle, LocalSession)
  assert (handle.work_dir, handle.iteration) == (None, 0)


def test_submit_points_at_session_when_iterations_is_zero():
  with pytest.raises(ValueError, match="ifed.session"):
    submit(_plan(), LocalDatastore(), iterations=0)


# --- LocalSession: the same handle shape as a remote Session ---

def test_local_session_reports_a_missing_parquet_before_compiling(tmp_path):
  missing = str(tmp_path / "absent.parquet")
  handle = session(_plan(), LocalDatastore(datasets=[ParquetDataset("Iris", missing)]))
  with pytest.raises(FileNotFoundError, match="Iris"):
    handle.step(None).result()
  assert handle.work_dir is None


def test_local_session_result_before_the_first_step_returns_initial_state():
  assert session(_plan(init=lambda: "initial"), LocalDatastore()).result() == "initial"


def test_local_session_cannot_cancel_an_iteration():
  with pytest.raises(ValueError, match="cancel"):
    session(_plan(), LocalDatastore()).cancel()


def test_local_session_close_before_a_step_removes_nothing():
  handle = session(_plan(), LocalDatastore())
  handle.close()
  assert handle.work_dir is None


def test_local_session_is_a_context_manager():
  with session(_plan(), LocalDatastore()) as handle:
    assert isinstance(handle, LocalSession)


# --- LocalSession's scratch dir and stepping, with the player's Run stubbed out ---

class _FakeRun:
  def __init__(self):
    self.iteration = 0
    self.seeded = []
    self.current = "initial"

  def state(self):
    return self.current

  def seed(self, state):
    self.seeded.append(state)
    self.current = state

  def step(self):
    self.iteration += 1
    self.current = f"state-{self.iteration}"
    return self.current


@pytest.fixture
def fake_run(monkeypatch, tmp_path):
  """Records the run_plan() calls and steps a sentinel Run, so no plan is compiled."""
  import ifed.player

  runs = []
  calls = []

  def run_plan(plan, **kwargs):
    calls.append(kwargs)
    run = _FakeRun()
    runs.append(run)
    return run

  monkeypatch.setattr(ifed.player, "run_plan", run_plan)
  parquet = tmp_path / "iris.parquet"
  parquet.write_bytes(b"")
  store = LocalDatastore(datasets=[ParquetDataset("Iris", str(parquet))] * 3)
  return calls, runs, store


def test_local_session_gives_the_player_one_agent_per_file_once(fake_run):
  calls, runs, store = fake_run
  handle = session(_plan(), store)
  handle.step(None).result()
  handle.step(None).result()
  assert len(calls) == 1
  assert len(calls[0]["agents"]) == 3
  assert list(calls[0]["agents"][0]) == ["Iris"]


def test_local_session_step_returns_each_iterations_state(fake_run):
  calls, runs, store = fake_run
  handle = session(_plan(), store)
  assert handle.step(None).result() == "state-1"
  assert handle.step(None).result() == "state-2"
  assert handle.iteration == 2
  assert handle.result() == "state-2"


def test_local_session_step_with_a_state_seeds_the_run(fake_run):
  calls, runs, store = fake_run
  handle = session(_plan(), store)
  handle.step(None).result()
  handle.step("mine").result()
  assert runs[0].seeded == ["mine"]


def test_local_session_step_defaults_to_current_state(fake_run):
  calls, runs, store = fake_run
  handle = session(_plan(), store)
  assert handle.step().result() == "state-1"


def test_local_session_close_removes_the_scratch_dir(fake_run):
  calls, runs, store = fake_run
  handle = session(_plan(), store)
  handle.step(None).result()
  scratch = handle.work_dir
  assert os.path.isdir(scratch)
  handle.close()
  assert not os.path.exists(scratch)


def test_local_session_after_close_starts_no_second_run(fake_run):
  calls, runs, store = fake_run
  handle = session(_plan(), store)
  handle.step(None).result()
  handle.close()
  with pytest.raises(ValueError, match="closed"):
    handle.step(None).result()
  assert len(calls) == 1


def test_local_session_result_survives_close(fake_run):
  calls, runs, store = fake_run
  handle = session(_plan(), store)
  handle.step(None).result()
  handle.close()
  assert handle.result() == "state-1"


def test_local_session_leaves_one_terminal_summary(fake_run, terminal, monkeypatch):
  from rich.live import Live
  summaries = []
  stop = Live.stop
  def record_stop(live):
    summaries.append(live.transient)
    stop(live)
  monkeypatch.setattr(Live, "stop", record_stop)
  _, _, store = fake_run
  with session(_plan(), store) as handle:
    handle.step().result()
    handle.step().result()
  handle.close()
  assert summaries == [True, True, False]
  assert handle._progress._last.message == "Completed"
  assert handle._progress._last.iteration == 2


def test_local_session_exceptional_exit_does_not_show_success(fake_run, notebook):
  _, _, store = fake_run
  with pytest.raises(RuntimeError, match="client failed"):
    with session(_plan(), store) as handle:
      handle.step().result()
      raise RuntimeError("client failed")
  assert "Session interrupted" in notebook.calls[-1][1]
  assert ">Completed</span>" not in notebook.calls[-1][1]


def test_local_session_keep_preserves_the_scratch_dir(fake_run):
  import shutil

  calls, runs, store = fake_run
  handle = session(_plan(), store, keep=True)
  handle.step(None).result()
  handle.close()
  assert os.path.isdir(handle.work_dir)
  shutil.rmtree(handle.work_dir, ignore_errors=True)


def test_local_step_is_a_future_and_rejects_overlap(fake_run, monkeypatch):
  _, runs, store = fake_run
  entered, release = Event(), Event()
  original = _FakeRun.step

  def blocked(run):
    entered.set()
    assert release.wait(5)
    return original(run)

  monkeypatch.setattr(_FakeRun, "step", blocked)
  with session(_plan(), store) as handle:
    future = handle.step()
    try:
      assert isinstance(future, Future)
      assert entered.wait(5)
      assert future.running()
      assert not future.cancel()
      with pytest.raises(TimeoutError):
        future.result(timeout=0.01)
      with pytest.raises(ValueError, match="already has an iteration"):
        handle.step()
    finally:
      release.set()
    assert future.result(timeout=5) == "state-1"
    assert handle.step().result(timeout=5) == "state-2"
    assert future.result() == "state-1"


@pytest.mark.parametrize("successful_first", [False, True])
@pytest.mark.parametrize("error_type", [RuntimeError, KeyboardInterrupt])
def test_local_failure_is_deferred_and_next_step_uses_last_success(
  fake_run, monkeypatch, successful_first, error_type
):
  _, runs, store = fake_run
  original = _FakeRun.step
  with session(_plan(), store) as handle:
    if successful_first:
      handle.step().result()

    def broken(run):
      run.current = "partial output"
      raise error_type("bad round")

    monkeypatch.setattr(_FakeRun, "step", broken)
    failed = handle.step("explicit input")
    with pytest.raises(error_type, match="bad round"):
      failed.result(timeout=5)
    with pytest.raises(error_type, match="bad round"):
      handle.result()
    assert runs[0].current == ("state-1" if successful_first else "initial")
    monkeypatch.setattr(_FakeRun, "step", original)
    assert handle.step().result(timeout=5) == ("state-2" if successful_first else "state-1")
    with pytest.raises(error_type, match="bad round"):
      failed.result()


def test_local_close_waits_before_removing_active_scratch(fake_run, monkeypatch):
  _, _, store = fake_run
  entered, release, closing, closed = Event(), Event(), Event(), Event()
  original = _FakeRun.step

  def blocked(run):
    entered.set()
    assert release.wait(5)
    return original(run)

  monkeypatch.setattr(_FakeRun, "step", blocked)
  handle = session(_plan(), store)
  future = handle.step()
  assert entered.wait(5)
  scratch = handle.work_dir
  original_close = handle._steps.close

  def close_steps():
    latest = original_close()
    closing.set()
    return latest

  monkeypatch.setattr(handle._steps, "close", close_steps)

  def close():
    handle.close()
    closed.set()

  thread = Thread(target=close)
  thread.start()
  try:
    assert closing.wait(5)
    assert not closed.is_set()
    assert os.path.isdir(scratch)
    with pytest.raises(ValueError, match="closed"):
      handle.step()
  finally:
    release.set()
    thread.join(5)
  assert closed.is_set()
  assert future.result() == "state-1"
  assert not os.path.exists(scratch)


def test_local_failed_start_cleans_scratch_before_retry(fake_run, monkeypatch):
  import ifed.player

  _, _, store = fake_run
  original = ifed.player.run_plan

  def fail(*args, **kwargs):
    raise RuntimeError("compile failed")

  with session(_plan(), store) as handle:
    monkeypatch.setattr(ifed.player, "run_plan", fail)
    with pytest.raises(RuntimeError, match="compile failed"):
      handle.step().result()
    assert not os.path.exists(handle.work_dir)
    monkeypatch.setattr(ifed.player, "run_plan", original)
    assert handle.step().result() == "state-1"


def test_local_sessions_serialize_execution(fake_run, monkeypatch):
  _, runs, store = fake_run
  entered, release = Event(), Event()
  original = _FakeRun.step

  def blocked(run):
    if not entered.is_set():
      entered.set()
      assert release.wait(5)
    return original(run)

  monkeypatch.setattr(_FakeRun, "step", blocked)
  with session(_plan(), store) as first, session(_plan(), store) as second:
    one = first.step()
    assert entered.wait(5)
    two = second.step()
    try:
      with pytest.raises(TimeoutError):
        two.result(timeout=0.05)
      assert len(runs) == 1
    finally:
      release.set()
    assert one.result(timeout=5) == two.result(timeout=5) == "state-1"


def test_local_session_reuses_display_and_isolates_rendering_failure(fake_run, notebook):
  import threading

  calls, runs, store = fake_run
  with session(_plan(), store) as handle:
    assert handle.step().result(timeout=5) == "state-1"
    notebook.failure = RuntimeError("display disconnected")
    assert handle.step().result(timeout=5) == "state-2"
  assert [call[2] for call in notebook.calls if call[0] == "display"] == [threading.get_ident()]
  assert any(call[2] != threading.get_ident() for call in notebook.calls if call[0] == "update")
  assert len(calls) == 1


@pytest.mark.parametrize("opener", [submit, session])
def test_progress_mode_is_validated_before_local_execution(opener):
  with pytest.raises(ValueError, match="progress must"):
    opener(_plan(), LocalDatastore(), progress="verbose")


@pytest.mark.parametrize("mode", [False, "auto"])
def test_local_progress_can_be_silent(fake_player, monkeypatch, capsys, mode):
  from ifed import _progress

  monkeypatch.setattr(_progress, "_notebook_renderer", lambda: None)
  calls, store = fake_player
  with submit(_plan(), store, progress=mode) as handle:
    assert handle.result() == "state"
  assert capsys.readouterr() == ("", "")
