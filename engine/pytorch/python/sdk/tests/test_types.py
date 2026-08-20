from ifed.types import (
  _DatasetMeta, _FieldDescriptor, Dataset,
  Integer, Float, Boolean, String, Categorical,
)


# --- _DatasetMeta ---

def test_dataset_metaclass_name():
  assert type(Dataset).__name__ == "_DatasetMeta"


def test_dataset_subclass_becomes_marked_view():
  class Foo(Dataset):
    pass
  assert Foo._ifed_dataset is True
  assert Foo.__module__.startswith("_ifed_view_Foo_")


def test_schema_less_dataset_has_empty_fields():
  class Iris(Dataset):
    pass
  assert Iris.schema == []


# --- Field descriptors ---

def test_integer_default():
  f = Integer()
  assert f.dtype == "int64"
  assert f.shape == ()
  assert f.bits == 64


def test_integer_32bit():
  f = Integer(bits=32)
  assert f.dtype == "int32"
  assert f.bits == 32


def test_integer_vector():
  f = Integer(64)
  assert f.shape == (64,)
  assert f.bits == 64


def test_integer_vector_32bit():
  f = Integer(64, bits=32)
  assert f.shape == (64,)
  assert f.dtype == "int32"


def test_float_default():
  f = Float()
  assert f.dtype == "float32"
  assert f.shape == ()
  assert f.bits == 32


def test_float_64bit():
  f = Float(bits=64)
  assert f.dtype == "float64"
  assert f.bits == 64


def test_float_vector():
  f = Float(128)
  assert f.shape == (128,)


def test_float_matrix():
  f = Float(3, 32, 32)
  assert f.shape == (3, 32, 32)


def test_float_vector_64bit():
  f = Float(128, bits=64)
  assert f.shape == (128,)
  assert f.bits == 64


def test_boolean_default():
  f = Boolean()
  assert f.dtype == "bool"
  assert f.shape == ()


def test_boolean_vector():
  f = Boolean(32)
  assert f.shape == (32,)


def test_string():
  f = String()
  assert f.dtype == "string"
  assert f.shape == ()


# --- Schema collection ---

def test_metaclass_collects_fields():
  class MyDs(Dataset):
    age = Integer()
    score = Float()
    name = String()

  assert len(MyDs.schema) == 3
  names = [f.name for f in MyDs.schema]
  assert "age" in names
  assert "score" in names
  assert "name" in names


def test_metaclass_sets_field_names():
  class MyDs(Dataset):
    x = Float(4)

  assert MyDs.schema[0].name == "x"
  assert MyDs.schema[0].dtype == "float32"
  assert MyDs.schema[0].shape == (4,)


def test_non_descriptor_attributes_ignored():
  class MyDs(Dataset):
    x = Float()
    SOME_CONST = 42

  assert len(MyDs.schema) == 1
  assert MyDs.schema[0].name == "x"


def test_integer_8bit():
  f = Integer(bits=8)
  assert f.dtype == "int8"
  assert f.bits == 8


def test_integer_16bit():
  f = Integer(bits=16)
  assert f.dtype == "int16"
  assert f.bits == 16


def test_integer_invalid_bits():
  import pytest
  with pytest.raises(ValueError, match="8, 16, 32, or 64"):
    Integer(bits=7)


def test_float_16bit():
  f = Float(bits=16)
  assert f.dtype == "float16"
  assert f.bits == 16


def test_float_invalid_bits():
  import pytest
  with pytest.raises(ValueError, match="16, 32, or 64"):
    Float(bits=8)


def test_categorical_default():
  f = Categorical()
  assert f.dtype == "categorical"
  assert f.shape == ()
  assert f.bits == 64


def test_categorical_vector():
  f = Categorical(32)
  assert f.dtype == "categorical"
  assert f.shape == (32,)
  assert f.bits == 64


def test_metaclass_collects_categorical():
  class MyDs(Dataset):
    x = Float()
    group = Categorical()
  names = [f.name for f in MyDs.schema]
  assert "group" in names
  dtypes = {f.name: f.dtype for f in MyDs.schema}
  assert dtypes["group"] == "categorical"


def test_descriptor_is_field_descriptor():
  assert isinstance(Integer(), _FieldDescriptor)
  assert isinstance(Float(), _FieldDescriptor)
  assert isinstance(Boolean(), _FieldDescriptor)
  assert isinstance(String(), _FieldDescriptor)
  assert isinstance(Categorical(), _FieldDescriptor)


def test_tags_default_empty():
  assert Integer().tags == []
  assert Float().tags == []
  assert String().tags == []


def test_tags_on_descriptor():
  f = String(tags=["categorical", "feature"])
  assert f.tags == ["categorical", "feature"]


def test_tags_on_all_types():
  assert Integer(tags=["key"]).tags == ["key"]
  assert Float(tags=["feature"]).tags == ["feature"]
  assert Boolean(tags=["target"]).tags == ["target"]
  assert Categorical(tags=["embed"]).tags == ["embed"]


def test_tags_schema_filter():
  class D(Dataset):
    a = String(tags=["categorical"])
    b = String(tags=["categorical"])
    c = String()
    x = Float(tags=["feature"])
  cat_names = [f.name for f in D.schema if "categorical" in f.tags]
  assert sorted(cat_names) == ["a", "b"]
