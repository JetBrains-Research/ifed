"""``Iris.from_rows`` and its three siblings: the Dataset class names its own data."""

import pytest
import torch

import ifed
from ifed import _viewgen
from ifed.task import (
  BuiltInDataset, FederatedDataset, FederatedDatastore, LocalDatastore, ParquetDataset, Plan,
  _check_datasets, session, submit,
)


class Iris(ifed.Dataset):
  sepal_length = ifed.Float()
  species = ifed.Integer()


class Reviews(ifed.Dataset):
  text = ifed.String()
  group = ifed.Categorical()
  label = ifed.Integer()


def _plan(*datasets) -> Plan:
  model = type("Model", (), {})
  if datasets:
    model._ifed_datasets = tuple(datasets)
  callbacks = {name: (lambda *a: None) for name in ("init", "prepare", "aggregate", "finalize")}
  return Plan(model=model, **callbacks)


# --- the helpers live on the generated view, and TorchScript never sees them ---

def test_every_dataset_carries_the_four_constructors():
  for helper in ("from_rows", "from_columns", "from_parquet", "from_federation"):
    assert callable(getattr(Iris, helper))


def test_the_constructors_stay_out_of_the_scripted_view():
  source = _viewgen.render("Iris", [("sepal_length", "float32")])
  assert "from_rows" not in source and "from_federation" not in source


# --- from_rows ---

def test_from_rows_names_the_dataset_after_the_class():
  data = Iris.from_rows([{"sepal_length": 5.1, "species": 0}])
  assert isinstance(data, BuiltInDataset)
  assert data.name == "Iris"
  assert data.rows == [{"sepal_length": 5.1, "species": 0}]


def test_from_rows_passes_the_declared_schema():
  data = Iris.from_rows([{"sepal_length": 5.1, "species": 0}])
  assert [descriptor.name for descriptor in data.schema] == ["sepal_length", "species"]


def test_from_rows_names_the_row_that_misses_a_field():
  with pytest.raises(ValueError) as excinfo:
    Iris.from_rows([{"sepal_length": 5.1, "species": 0}, {"sepal_length": 4.9}])
  message = str(excinfo.value)
  assert "row 1" in message and "species" in message


def test_from_rows_rejects_a_number_where_the_class_declares_text():
  with pytest.raises(TypeError, match="String"):
    Reviews.from_rows([{"text": 7, "group": "a", "label": 1}])


def test_from_rows_rejects_text_where_the_class_declares_a_number():
  with pytest.raises(TypeError, match="tensors"):
    Reviews.from_rows([{"text": "good", "group": "a", "label": "one"}])


def test_from_rows_takes_a_categorical_as_its_text():
  data = Reviews.from_rows([{"text": "good", "group": "a", "label": 1}])
  assert data.rows[0]["group"] == "a"


def test_from_rows_takes_a_categorical_as_its_index():
  data = Reviews.from_rows([{"text": "good", "group": 3, "label": 1}])
  assert data.rows[0]["group"] == 3


def test_from_rows_still_rejects_an_empty_list():
  with pytest.raises(ValueError, match="rows="):
    Iris.from_rows([])


# --- from_columns ---

def test_from_columns_preserves_columns():
  data = Reviews.from_columns(text=["good", "bad"], group=["a", "b"], label=[1, 0])
  assert data.name == "Reviews"
  assert data.columns == {"text": ["good", "bad"], "group": ["a", "b"], "label": [1, 0]}
  assert data.rows is None


def test_from_columns_takes_a_tensor_column():
  values = torch.tensor([5.1, 4.9])
  data = Iris.from_columns(sepal_length=values, species=[0, 1])
  assert data.columns["sepal_length"] is values
  assert data.columns["species"] == [0, 1]


def test_from_columns_checks_declared_fields():
  with pytest.raises(ValueError, match="species"):
    Iris.from_columns(sepal_length=[5.1, 4.9])


def test_from_columns_rejects_columns_of_different_lengths():
  with pytest.raises(ValueError, match="different lengths"):
    Iris.from_columns(sepal_length=[5.1, 4.9], species=[0])


def test_from_columns_rejects_a_bare_string_column():
  with pytest.raises(TypeError, match="one value per record"):
    Reviews.from_columns(text="good", group=["a"], label=[1])


def test_from_columns_rejects_a_column_with_no_length():
  with pytest.raises(TypeError, match="one value per record"):
    Iris.from_columns(sepal_length=5.1, species=0)


def test_from_columns_rejects_a_scalar_tensor():
  with pytest.raises(TypeError, match="one value per record"):
    Iris.from_columns(sepal_length=torch.tensor(5.1), species=[0])


def test_dataset_requires_exactly_one_input_format():
  with pytest.raises(ValueError, match="exactly one"):
    BuiltInDataset("Iris", [{"species": 0}], columns={"species": [0]})
  with pytest.raises(ValueError, match="exactly one"):
    BuiltInDataset("Iris")


def test_from_columns_needs_a_column():
  with pytest.raises(ValueError, match="at least one column"):
    Iris.from_columns()


def test_from_columns_rejects_empty_columns():
  with pytest.raises(ValueError, match="no records"):
    Iris.from_columns(sepal_length=[], species=[])


# --- from_parquet ---

def test_from_parquet_names_the_dataset_after_the_class(tmp_path):
  data = Iris.from_parquet(tmp_path / "iris.parquet")
  assert isinstance(data, ParquetDataset)
  assert data.name == "Iris"
  assert data.path == str(tmp_path / "iris.parquet")


def test_from_parquet_keeps_the_transform():
  transform = lambda table: table
  assert Iris.from_parquet("iris.parquet", transform).transform is transform


def test_from_parquet_still_requires_a_path():
  with pytest.raises(ValueError, match="path="):
    Iris.from_parquet("")


# --- from_federation ---

def test_from_federation_asks_the_agents_for_this_class():
  data = Iris.from_federation()
  assert isinstance(data, FederatedDataset)
  assert (data.name, data.min_count, data.alias) == ("Iris", 1, None)


def test_from_federation_carries_the_requirements():
  data = Iris.from_federation(min_count=100, slice=10, version="2.0.0")
  assert (data.min_count, data.slice, data.version) == (100, 10, "2.0.0")


def test_from_federation_with_a_physical_name_aliases_the_class():
  data = Iris.from_federation(name="iris_v2", min_count=7)
  assert (data.name, data.alias, data.min_count) == ("iris_v2", "Iris", 7)


# --- submit()/session(): the datastore against what the plan reads ---

def test_submit_rejects_a_datastore_holding_another_dataset():
  store = LocalDatastore(datasets=[Reviews.from_rows([{"text": "a", "group": "x", "label": 1}])])
  with pytest.raises(ValueError) as excinfo:
    submit(_plan(Iris), store)
  message = str(excinfo.value)
  assert "Reviews" in message and "Iris" in message


def test_session_rejects_a_datastore_holding_another_dataset():
  store = LocalDatastore(datasets=[Reviews.from_rows([{"text": "a", "group": "x", "label": 1}])])
  with pytest.raises(ValueError, match="Iris"):
    session(_plan(Iris), store)


def test_submit_rejects_a_datastore_missing_one_of_two_datasets():
  store = LocalDatastore(datasets=[Iris.from_parquet("iris.parquet")])
  with pytest.raises(ValueError, match="Reviews"):
    submit(_plan(Iris, Reviews), store)


def test_a_matching_local_datastore_passes():
  store = LocalDatastore(datasets=[Iris.from_parquet("a.parquet"), Iris.from_parquet("b.parquet")])
  assert submit(_plan(Iris), store) is not None


@pytest.mark.parametrize("run", [submit, session])
def test_a_federated_override_naming_an_unknown_dataset_is_rejected(run, monkeypatch):
  def unexpected_submission(*args, **kwargs):
    pytest.fail("Invalid dataset names must be rejected before driver submission.")

  monkeypatch.setattr("ifed.remote._client.submit_to_driver", unexpected_submission)
  store = FederatedDatastore(server="https://ifed.example.org", datasets=[FederatedDataset("Petals", min_count=5)])
  with pytest.raises(ValueError, match="Unknown dataset"):
    run(_plan(Iris), store)


def test_a_federated_override_carrying_the_alias_passes():
  store = FederatedDatastore(server="https://ifed.example.org", datasets=[Iris.from_federation(name="iris_v2")])
  _check_datasets(_plan(Iris), store, "submit")


def test_a_hand_written_plan_is_left_alone():
  store = LocalDatastore(datasets=[Reviews.from_rows([{"text": "a", "group": "x", "label": 1}])])
  _check_datasets(_plan(), store, "submit")
