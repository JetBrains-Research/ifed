import pytest
import torch
from ifed._types import Field, State, field, state, _DatasetMeta, Dataset


# --- Field descriptor ---

def test_field_default_dtype_is_float():
  f = Field()
  assert f.dtype == float


def test_field_custom_dtype():
  f = Field(dtype=int)
  assert f.dtype == int


def test_field_size_none_by_default():
  f = Field()
  assert f.size is None


def test_field_custom_size():
  f = Field(dtype=float, size=4)
  assert f.size == 4


def test_field_set_name_binds_name_and_owner():
  class MyDs(Dataset):
    x = field(float)

  f = MyDs.__dict__["x"]
  assert f.name == "x"
  assert f.owner is MyDs


def test_field_set_name_sets_field_type():
  class MyDs(Dataset):
    x = field(int)

  f = MyDs.__dict__["x"]
  assert f.field_type == int


def test_field_width_without_size_is_1():
  f = Field(dtype=float)
  f.name = "x"
  f.owner = object
  f.field_type = float
  assert f.width == 1


def test_field_width_with_size():
  f = Field(dtype=float, size=8)
  f.name = "x"
  f.owner = object
  f.field_type = float
  assert f.width == 8


def test_field_repr_without_size():
  class MyDs(Dataset):
    alpha = field(float)

  f = MyDs.__dict__["alpha"]
  r = repr(f)
  assert "MyDs.alpha" in r
  assert "float" in r
  assert "size" not in r


def test_field_repr_with_size():
  class MyDs(Dataset):
    vec = field(float, size=3)

  f = MyDs.__dict__["vec"]
  r = repr(f)
  assert "size=3" in r


def test_field_class_access_returns_descriptor():
  class MyDs(Dataset):
    x = field(float)

  assert isinstance(MyDs.x, Field)


def test_field_instance_access_returns_none_before_set():
  class MyDs(Dataset):
    x = field(float)

  obj = object.__new__(MyDs)
  assert obj.x is None


def test_field_instance_set_and_get():
  class MyDs(Dataset):
    x = field(float)

  obj = object.__new__(MyDs)
  obj.x = 42.0
  assert obj.x == 42.0


# --- State descriptor ---

def test_state_default_dtype_is_int():
  s = State()
  assert s.dtype == int


def test_state_custom_dtype():
  s = State(dtype=float)
  assert s.dtype == float


def test_state_set_name_binds_name_and_owner():
  class MyDs(Dataset):
    counter = state(int)

  s = MyDs.__dict__["counter"]
  assert s.name == "counter"
  assert s.owner is MyDs


def test_state_class_access_returns_descriptor():
  class MyDs(Dataset):
    counter = state(int)

  assert isinstance(MyDs.counter, State)


def test_state_instance_default_via_dtype():
  class MyDs(Dataset):
    counter = state(int)

  obj = object.__new__(MyDs)
  # int() == 0
  assert MyDs.__dict__["counter"].__get__(obj, MyDs) == 0


def test_state_float_default_is_zero():
  class MyDs(Dataset):
    val = state(float)

  obj = object.__new__(MyDs)
  assert MyDs.__dict__["val"].__get__(obj, MyDs) == 0.0


def test_state_instance_set_and_get():
  class MyDs(Dataset):
    counter = state(int)

  obj = object.__new__(MyDs)
  MyDs.__dict__["counter"].__set__(obj, 99)
  assert MyDs.__dict__["counter"].__get__(obj, MyDs) == 99


# --- factory functions ---

def test_field_factory_returns_field_instance():
  f = field(float)
  assert isinstance(f, Field)


def test_field_factory_passes_dtype_and_size():
  f = field(int, size=5)
  assert f.dtype == int
  assert f.size == 5


def test_state_factory_returns_state_instance():
  s = state(int)
  assert isinstance(s, State)


def test_state_factory_passes_dtype():
  s = state(float)
  assert s.dtype == float


# --- _DatasetMeta metaclass ---

def test_dataset_base_class_record_is_none():
  assert Dataset.Record is None


def test_dataset_subclass_with_fields_gets_record():
  class Iris(Dataset):
    sepal_length = field(float)
    sepal_width = field(float)

  assert Iris.Record is not None


def test_record_is_namedtuple():
  class Iris(Dataset):
    a = field(float)
    b = field(float)

  rec = Iris.Record(a=torch.tensor(1.0), b=torch.tensor(2.0))
  assert rec.a == torch.tensor(1.0)
  assert rec.b == torch.tensor(2.0)


def test_record_field_names_match_field_descriptors():
  class Pts(Dataset):
    x = field(float)
    y = field(float)
    z = field(float)

  assert set(Pts.Record._fields) == {"x", "y", "z"}


def test_record_qualname_set_correctly():
  class Pts(Dataset):
    x = field(float)

  assert Pts.Record.__qualname__ == "Pts.Record"


def test_dataset_with_no_fields_has_no_record():
  class Empty(Dataset):
    pass

  assert Empty.Record is None


def test_dataset_with_only_states_has_no_record():
  class Builder(Dataset):
    counter = state(int)

  assert Builder.Record is None


def test_dataset_mixed_fields_and_states_record_contains_only_fields():
  class Mixed(Dataset):
    x = field(float)
    counter = state(int)

  assert Mixed.Record is not None
  assert "x" in Mixed.Record._fields
  assert "counter" not in Mixed.Record._fields


# --- Dataset._get_fields() and _get_states() ---

def test_get_fields_returns_field_instances():
  class Ds(Dataset):
    a = field(float)
    b = field(int)

  fields = Ds._get_fields()
  assert all(isinstance(f, Field) for f in fields)
  assert {f.name for f in fields} == {"a", "b"}


def test_get_states_returns_state_instances():
  class Ds(Dataset):
    a = field(float)
    c = state(int)

  states = Ds._get_states()
  assert all(isinstance(s, State) for s in states)
  assert {s.name for s in states} == {"c"}


def test_get_fields_empty_when_no_fields():
  class Ds(Dataset):
    c = state(int)

  assert Ds._get_fields() == []


def test_get_states_empty_when_no_states():
  class Ds(Dataset):
    a = field(float)

  assert Ds._get_states() == []


def test_get_fields_excludes_states():
  class Ds(Dataset):
    x = field(float)
    counter = state(int)

  field_names = {f.name for f in Ds._get_fields()}
  assert "counter" not in field_names


def test_get_states_excludes_fields():
  class Ds(Dataset):
    x = field(float)
    counter = state(int)

  state_names = {s.name for s in Ds._get_states()}
  assert "x" not in state_names


# --- Record creation and access ---

def test_record_creation_by_keyword():
  class Ds(Dataset):
    v = field(float)

  t = torch.tensor(3.14)
  rec = Ds.Record(v=t)
  assert torch.equal(rec.v, t)


def test_record_is_immutable_namedtuple():
  class Ds(Dataset):
    v = field(float)

  rec = Ds.Record(v=torch.tensor(1.0))
  with pytest.raises((AttributeError, TypeError)):
    rec.v = torch.tensor(2.0)
