"""``dataset_columns``: the columns a materialized dataset file holds, read off a parquet table.

The same function builds what ``plan.loss`` scores and what a local run writes to disk, so the
tensor a column becomes -- its width, its nulls, its text -- is asserted here once.
"""

import pytest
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
