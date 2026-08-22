"""Plan, the two datastores, and submit()'s dispatch — all validated before anything runs."""

import dataclasses
import os

import pytest

from ifed.task import (
  FederatedDataset, FederatedDatastore, LocalDatastore, LocalTask, ParquetDataset, Plan, submit,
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


def test_plan_export_and_init_dir_default_to_none():
  plan = _plan()
  assert (plan.export, plan.init_dir) == (None, None)


# --- FederatedDatastore: the agents and what they must hold ---

def test_federated_datastore_defaults_match_the_driver_defaults():
  store = FederatedDatastore()
  assert (store.server, store.population, store.cardinality) == ("prod", "/", 2)
  assert store.runtime_version == "*"
  assert store.datasets is None


def test_federated_datastore_is_frozen():
  store = FederatedDatastore()
  with pytest.raises(dataclasses.FrozenInstanceError):
    store.cardinality = 5


def test_federated_datastore_takes_no_positional_arguments():
  with pytest.raises(TypeError):
    FederatedDatastore("stgn")


def test_federated_datastore_rejects_a_cardinality_below_one():
  with pytest.raises(ValueError, match="cardinality"):
    FederatedDatastore(cardinality=0)


def test_federated_datastore_validates_its_datasets():
  with pytest.raises(ValueError, match="minCount"):
    FederatedDatastore(datasets=[FederatedDataset(name="Iris", min_count=-1)])


def test_federated_datastore_carries_the_agent_requirements():
  store = FederatedDatastore(gpu=True, memory_mb=4096, platform="linux")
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


@pytest.mark.parametrize("driver_only", ["assign_delta", "metrics", "metrics_project"])
def test_submit_rejects_driver_settings_on_a_local_datastore(driver_only):
  value = 1 if driver_only == "assign_delta" else "prometheus"
  with pytest.raises(ValueError, match=driver_only):
    submit(_plan(), LocalDatastore(), **{driver_only: value})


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


def test_local_task_export_without_an_export_callback_says_so():
  task = submit(_plan(), LocalDatastore())
  with pytest.raises(ValueError, match="export"):
    task.export(os.devnull)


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
  assert len(calls[0]["parquets"]) == 3
  assert calls[0]["iterations"] == 4
  assert list(calls[0]["parquets"][0]) == ["Iris"]


def test_local_run_happens_once_however_often_it_is_asked_for(fake_player):
  calls, store = fake_player
  task = submit(_plan(), store)
  task.wait()
  assert task.result() == "state"
  assert task.wait().result() == "state"
  assert len(calls) == 1


def test_local_task_close_removes_the_scratch_dir(fake_player):
  calls, store = fake_player
  task = submit(_plan(), store)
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


def test_local_task_export_runs_the_plans_export_on_the_result(fake_player, tmp_path):
  calls, store = fake_player
  exported = []
  out_dir = tmp_path / "out"
  with submit(_plan(export=lambda state, d: exported.append((state, d))), store) as task:
    task.export(str(out_dir))
  assert exported == [("state", str(out_dir))]
  assert out_dir.is_dir()
