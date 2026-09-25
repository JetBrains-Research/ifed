"""``dataset_columns``: the columns a materialized dataset file holds, read off a parquet table.

The same function builds what ``plan.loss`` scores and what a local run writes to disk, so the
tensor a column becomes -- its width, its nulls, its text -- is asserted here once.
"""

from typing import List, NamedTuple

import pytest
import numpy as np
import torch

import ifed
from ifed import Boolean, Dataset, Float, Integer, String
from ifed.player import dataset_columns


def _parquet(tmp_path, name, columns) -> str:
  import pyarrow as pa
  import pyarrow.parquet as pq

  path = str(tmp_path / f"{name}.parquet")
  pq.write_table(pa.table(columns), path)
  return path


class Widths(Dataset):
  half = Float(bits=16)
  single = Float()
  double = Float(bits=64)
  tiny = Integer(bits=8)
  wide = Integer()
  flag = Boolean()


def test_every_declared_width_reads_off_the_file_at_that_width(tmp_path):
  import pyarrow as pa

  path = _parquet(tmp_path, "widths", {
    "half": pa.array([1.5, 2.5], type=pa.float16()),
    "single": pa.array([1.5, 2.5], type=pa.float32()),
    "double": pa.array([1.5, 2.5], type=pa.float64()),
    "tiny": pa.array([1, 2], type=pa.int8()),
    "wide": pa.array([1, 2], type=pa.int64()),
    "flag": pa.array([True, False], type=pa.bool_()),
  })
  columns, metadata = dataset_columns("Widths", path, Widths)
  assert metadata == {}
  assert {name: column.dtype for name, column in columns.items()} == {
    "half": torch.float16, "single": torch.float32, "double": torch.float64,
    "tiny": torch.int8, "wide": torch.int64, "flag": torch.bool,
  }
  assert torch.equal(columns["single"], torch.tensor([1.5, 2.5]))
  assert torch.equal(columns["tiny"], torch.tensor([1, 2], dtype=torch.int8))
  assert torch.equal(columns["flag"], torch.tensor([True, False]))


class Holed(Dataset):
  value = Float()
  tag = Integer()
  flag = Boolean()


def test_a_column_holding_nulls_carries_a_mask_and_a_filled_column(tmp_path):
  """A null-free column is read off arrow's buffer whole and one with nulls row by row, so
  both paths are asserted to leave the same layout: the column, plus its mask beside it."""
  import pyarrow as pa

  path = _parquet(tmp_path, "holed", {
    "value": pa.array([1.0, None, 3.0], type=pa.float32()),
    "tag": pa.array([1, 2, None], type=pa.int64()),
    "flag": pa.array([True, False, True], type=pa.bool_()),
  })
  columns, metadata = dataset_columns("Holed", path, Holed)
  assert metadata["null_columns"] == "value,tag"
  assert torch.equal(columns["value.__null__"], torch.tensor([False, True, False]))
  assert torch.equal(columns["tag.__null__"], torch.tensor([False, False, True]))
  # the fill each kind takes: a float hole is not a number, an int hole is zero
  assert columns["value"][0].item() == 1.0 and bool(columns["value"][1].isnan())
  assert torch.equal(columns["tag"], torch.tensor([1, 2, 0]))
  assert "flag.__null__" not in columns


class Texts(Dataset):
  label = String()
  score = Float()


def test_a_text_column_is_split_into_offsets_and_bytes(tmp_path):
  import pyarrow as pa

  path = _parquet(tmp_path, "texts", {
    "label": pa.array(["ab", "c"], type=pa.string()),
    "score": pa.array([1.0, 2.0], type=pa.float32()),
  })
  columns, metadata = dataset_columns("Texts", path, Texts)
  assert metadata["string_columns"] == "label"
  assert torch.equal(columns["label.__offsets__"], torch.tensor([0, 2, 3]))
  assert bytes(columns["label.__data__"].tolist()) == b"abc"


class Narrow(Dataset):
  a = Float()


def test_a_column_wider_than_the_plan_declares_names_both_ways_out(tmp_path):
  """pandas and pyarrow write a float column as double, so this is the first thing a
  hand-written holdout file hits: the message has to name a way out, not just the mismatch."""
  import pyarrow as pa

  path = _parquet(tmp_path, "narrow", {"a": pa.array([1.0], type=pa.float64())})
  with pytest.raises(ValueError) as caught:
    dataset_columns("Narrow", path, Narrow)
  message = str(caught.value)
  assert "the plan declares torch.float32 and the file carries double" in message
  assert "Float(bits=64)" in message
  assert "transform=" in message and "cast('float32')" in message


class Small(Dataset):
  a = Integer(bits=32)


def test_an_integer_of_another_width_is_refused_the_same_way(tmp_path):
  import pyarrow as pa

  path = _parquet(tmp_path, "small", {"a": pa.array([1], type=pa.int64())})
  with pytest.raises(ValueError, match=r"declares torch.int32 and the file carries int64"):
    dataset_columns("Small", path, Small)


def test_rows_written_by_hand_carry_the_same_columns_as_the_file(tmp_path):
  """``BuiltInDataset`` rows and a parquet file are the two shapes a dataset arrives in, and a
  plan reads one the same as the other."""
  import pyarrow as pa

  path = _parquet(tmp_path, "same", {
    "single": pa.array([1.5, 2.5], type=pa.float32()),
    "wide": pa.array([1, 2], type=pa.int64()),
  })

  class Pair(Dataset):
    single = Float()
    wide = Integer()

  from_file, _ = dataset_columns("Pair", path, Pair)
  from_rows, _ = dataset_columns(
    "Pair", [{"single": 1.5, "wide": 1}, {"single": 2.5, "wide": 2}], Pair,
  )
  assert set(from_file) == set(from_rows)
  for name, column in from_file.items():
    assert torch.equal(column, from_rows[name]), name


@pytest.mark.parametrize("on_disk", [False, True])
@pytest.mark.parametrize("value, descriptor, expected", [
  ([1, 16777217], Integer(2), torch.tensor([[1, 16777217]])),
  ([[1, 2], [3, 4]], Integer(2, 2), torch.tensor([[[1, 2], [3, 4]]])),
  ([True, False], Boolean(2), torch.tensor([[True, False]])),
  ([1.5, 2.5], Float(2), torch.tensor([[1.5, 2.5]])),
  (torch.tensor([1, 2], dtype=torch.int32), Integer(2, bits=32),
   torch.tensor([[1, 2]], dtype=torch.int32)),
])
def test_row_vectors_preserve_numeric_types(tmp_path, on_disk, value, descriptor, expected):
  from safetensors.torch import load_file
  from ifed.player import _materialize_agent, _meta_from_schema

  class Vectors(Dataset):
    values = descriptor

  rows = [{"values": value}]
  if on_disk:
    _materialize_agent({"Vectors": rows}, str(tmp_path), {"Vectors": _meta_from_schema(Vectors)})
    columns = load_file(str(tmp_path / "Vectors.safetensors"))
  else:
    columns, _ = dataset_columns("Vectors", rows, Vectors)
  torch.testing.assert_close(columns["values"], expected)


def test_float_lists_remain_float32_with_a_different_torch_default():
  class Vectors(Dataset):
    values = Float(2)

  previous = torch.get_default_dtype()
  try:
    torch.set_default_dtype(torch.float64)
    columns, _ = dataset_columns("Vectors", [{"values": [1.5, 2.5]}], Vectors)
  finally:
    torch.set_default_dtype(previous)
  assert columns["values"].dtype == torch.float32


@pytest.fixture(params=[("memory", "rows"), ("disk", "rows"),
                       ("memory", "columns"), ("disk", "columns")])
def row_columns(request, tmp_path):
  from safetensors.torch import load_file
  from ifed.player import _materialize_agent, _meta_from_schema

  def materialize(dataset, rows):
    location, layout = request.param
    if layout == "columns" and isinstance(rows, list):
      rows = {key: [row[key] for row in rows] for key in rows[0]}
    if location == "memory":
      return dataset_columns(dataset.__name__, rows, dataset)[0]
    _materialize_agent({dataset.__name__: rows}, str(tmp_path),
                       {dataset.__name__: _meta_from_schema(dataset)})
    return load_file(str(tmp_path / f"{dataset.__name__}.safetensors"))
  return materialize


@pytest.mark.parametrize("bits", [16, 32, 64])
@pytest.mark.parametrize("constructor", ["from_rows", "from_columns"])
def test_declared_float_precision_survives_materialization(row_columns, bits, constructor):
  class Precise(Dataset):
    value = Float(bits=bits)

  value = 16777217.0 if bits == 64 else 1.5
  data = (Precise.from_rows([{"value": value}]) if constructor == "from_rows"
          else Precise.from_columns(value=[value]))
  column = row_columns(Precise, data._source)["value"]
  assert column.dtype == getattr(torch, f"float{bits}")
  assert column.item() == value


@pytest.mark.parametrize("bits", [8, 16, 32, 64])
@pytest.mark.parametrize("tensor_input", [False, True])
def test_integer_boundaries_survive_materialization(row_columns, bits, tensor_input):
  class Bounded(Dataset):
    value = Integer(bits=bits)

  dtype = getattr(torch, f"int{bits}")
  limits = torch.iinfo(dtype)
  values = [limits.min, limits.max]
  data = Bounded.from_columns(value=torch.tensor(values) if tensor_input else values)
  column = row_columns(Bounded, data._source)["value"]
  assert column.dtype == dtype
  assert column.tolist() == values


@pytest.mark.parametrize("value", [128, -129, torch.tensor(128), torch.tensor(-129)])
def test_integer_overflow_is_rejected_before_casting(row_columns, value):
  class Bounded(Dataset):
    value = Integer(bits=8)

  with pytest.raises(ValueError, match=r"Bounded.*value.*outside torch.int8 range"):
    row_columns(Bounded, [{"value": value}])


@pytest.mark.parametrize("bits", [8, 16, 32, 64])
@pytest.mark.parametrize("side", ["min", "max"])
def test_python_integers_outside_declared_range_are_rejected(row_columns, bits, side):
  class Bounded(Dataset):
    value = Integer(bits=bits)

  limits = torch.iinfo(getattr(torch, f"int{bits}"))
  value = limits.min - 1 if side == "min" else limits.max + 1
  with pytest.raises(ValueError, match=rf"Bounded.*value.*outside torch.int{bits} range"):
    row_columns(Bounded, [{"value": value}])


@pytest.mark.parametrize("value, descriptor", [
  (1.5, Integer()), (torch.tensor(1.5), Integer()),
  (1, Boolean()), (None, Float()), (1 + 2j, Float()),
])
def test_incompatible_numeric_values_are_rejected(row_columns, value, descriptor):
  class Typed(Dataset):
    value = descriptor

  with pytest.raises(TypeError, match=r"Typed.*value.*expected torch"):
    row_columns(Typed, [{"value": value}])


@pytest.mark.parametrize("value, shape", [
  ([1, 2], ()), ([1], (2,)), ([[1, 2]], (2,)),
  ([[1, 2], [3]], (2, 2)), (torch.ones(2, 1), (2,)),
])
def test_row_shape_must_match_the_declaration(row_columns, value, shape):
  class Shaped(Dataset):
    value = Float(*shape)

  with pytest.raises(ValueError, match=r"Shaped.*value.*shape"):
    row_columns(Shaped, [{"value": value}])


def test_double_tensor_vectors_keep_precision_and_do_not_mutate_input(row_columns):
  class Precise(Dataset):
    value = Float(2, bits=64)

  values = torch.tensor([[16777217.0, 0.123456789]], dtype=torch.float64, requires_grad=True)
  original = values.detach().clone()
  column = row_columns(Precise, Precise.from_columns(value=values)._source)["value"]
  torch.testing.assert_close(column, original, rtol=0, atol=0)
  column.zero_()
  torch.testing.assert_close(values, original, rtol=0, atol=0)


def test_float_overflow_is_rejected(row_columns):
  class Half(Dataset):
    value = Float(bits=16)

  with pytest.raises(ValueError, match=r"Half.*value.*overflows torch.float16"):
    row_columns(Half, [{"value": 100000.0}])


def test_strings_and_text_categories_keep_utf8_encoding(row_columns):
  class Text(Dataset):
    value = String()
    category = ifed.Categorical()

  columns = row_columns(Text, [{"value": "héllo", "category": "猫"}, {"value": "", "category": ""}])
  assert bytes(columns["value.__data__"].tolist()).decode() == "héllo"
  assert columns["value.__offsets__"].tolist() == [0, 6, 6]
  assert bytes(columns["category.__data__"].tolist()).decode() == "猫"


def test_invalid_later_string_row_is_reported(row_columns):
  class Text(Dataset):
    value = String()

  with pytest.raises(TypeError, match=r"Text.*value.*row 1.*string"):
    row_columns(Text, [{"value": "valid"}, {"value": 7}])


def test_compiled_schema_preserves_width_and_shape(tmp_path):
  import json
  from safetensors.torch import load_file
  from ifed.player import _materialize_agent, _read_dataset_meta

  config = tmp_path / "config.json"
  config.write_text(json.dumps({"datasets": {"Precise": {"fields": [
    {"name": "value", "type": "float64", "shape": [2]},
  ]}}}))
  meta = _read_dataset_meta(str(config))
  _materialize_agent({"Precise": [{"value": [16777217.0, 1.5]}]}, str(tmp_path), meta)
  column = load_file(str(tmp_path / "Precise.safetensors"))["value"]
  assert column.dtype == torch.float64
  assert column.tolist() == [[16777217.0, 1.5]]
  with pytest.raises(ValueError, match="shape"):
    _materialize_agent({"Precise": [{"value": [1.0]}]}, str(tmp_path), meta)


class PreciseRows(Dataset):
  value = Float(bits=64)


class PreciseTotal(NamedTuple):
  value: float


def precise_sum(data: PreciseRows) -> PreciseTotal:
  return PreciseTotal(float(data.value.tensor().sum().item()))


def combine_precise(states: List[PreciseTotal]) -> PreciseTotal:
  return PreciseTotal(sum(state.value for state in states))


@pytest.mark.parametrize("constructor", ["from_rows", "from_columns"])
def test_double_precision_survives_a_real_collection_round(constructor):
  plan = ifed.build_collect(map=precise_sum, reduce=combine_precise)
  data = (PreciseRows.from_rows([{"value": 16777217.0}]) if constructor == "from_rows"
          else PreciseRows.from_columns(value=torch.tensor([16777217.0], dtype=torch.float64)))
  store = ifed.LocalDatastore(datasets=[data])
  with ifed.submit(plan, store) as task:
    assert task.wait().result().value == 16777217.0


@pytest.mark.parametrize("kind", ["tensor", "numpy", "reversed_numpy", "bfloat16"])
def test_whole_columns_support_noncontiguous_inputs_without_aliasing(row_columns, kind):
  class Matrix(Dataset):
    value = Float(2)

  tensor = torch.arange(6, dtype=torch.float32).reshape(2, 3).T
  values = (tensor if kind == "tensor" else tensor.to(torch.bfloat16) if kind == "bfloat16"
            else tensor.numpy()[::-1] if kind == "reversed_numpy" else tensor.numpy())
  expected = values.float().clone() if isinstance(values, torch.Tensor) else torch.tensor(values.copy())
  column = row_columns(Matrix, Matrix.from_columns(value=values)._source)["value"]
  torch.testing.assert_close(column, expected)
  assert column.is_contiguous()
  column.zero_()
  actual = values.float() if isinstance(values, torch.Tensor) else torch.tensor(values.copy())
  torch.testing.assert_close(actual, expected)


@pytest.mark.parametrize("values, descriptor, error, message", [
  (torch.tensor([128]), Integer(bits=8), ValueError, "outside torch.int8 range"),
  (np.array([2 ** 63], dtype=np.uint64), Integer(), ValueError, "outside torch.int64 range"),
  (torch.tensor([1.5]), Integer(), TypeError, "expected torch.int64"),
  (torch.tensor([1]), Boolean(), TypeError, "expected torch.bool"),
  (torch.tensor([100000.0]), Float(bits=16), ValueError, "overflows torch.float16"),
  (torch.ones(2, 1), Float(2), ValueError, "expected column shape"),
])
def test_whole_numeric_columns_keep_validation(row_columns, values, descriptor, error, message):
  class Typed(Dataset):
    value = descriptor

  with pytest.raises(error, match=message):
    row_columns(Typed, Typed.from_columns(value=values)._source)


def test_columns_changed_after_construction_are_revalidated(row_columns):
  class Pair(Dataset):
    x = Float()
    y = Float()

  data = Pair.from_columns(x=[1.0], y=[2.0])
  data.columns["y"].append(3.0)
  with pytest.raises(ValueError, match="different lengths"):
    row_columns(Pair, data._source)
  del data.columns["y"]
  with pytest.raises(ValueError, match="missing columns.*y"):
    row_columns(Pair, data._source)


def test_undeclared_columns_keep_inferred_types(row_columns):
  class Partial(Dataset):
    value = Float()

  source = dict(value=[1.0, 2.0], tensor=torch.tensor([1.0, 2.0], dtype=torch.float64),
                integers=np.array([1, 2], dtype=np.int32)[::-1],
                floats=np.array([1.0, 2.0], dtype=np.float64)[::-1], flags=[True, False])
  rows = [{name: values[index] for name, values in source.items()} for index in range(2)]
  expected = row_columns(Partial, rows)
  actual = row_columns(Partial, Partial.from_columns(**source)._source)
  for name in expected:
    torch.testing.assert_close(actual[name], expected[name])


@pytest.mark.parametrize("device", ["mps", "cuda"])
def test_device_tensor_columns_materialize_on_cpu(row_columns, device):
  available = torch.backends.mps.is_available() if device == "mps" else torch.cuda.is_available()
  if not available:
    pytest.skip(f"{device} unavailable")

  class DeviceData(Dataset):
    value = Float()

  values = torch.tensor([1.5, 2.5], device=device, requires_grad=True)
  column = row_columns(DeviceData, DeviceData.from_columns(value=values)._source)["value"]
  torch.testing.assert_close(column, torch.tensor([1.5, 2.5]))
  assert not column.requires_grad
  assert values.device.type == device
