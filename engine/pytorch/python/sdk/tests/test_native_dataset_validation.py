import random

import pytest
import torch

from ifed_agent_abi import get_library
from helpers import string_column

get_library()
Dataset = torch.classes.ifed.Dataset
StringColumn = torch.classes.ifed.StringColumn
PRIVATE = "PRIVATE_DATASET_SENTINEL"


def dataset(tensors=None, strings=None, masks=None, categoricals=None):
  return Dataset.create(tensors or {}, strings or {}, masks or {}, categoricals or [])


def rejects(call, code):
  with pytest.raises(RuntimeError) as error:
    call()
  assert code in str(error.value)
  assert PRIVATE not in str(error.value)
  assert dataset({"ok": torch.arange(2)}).filter(torch.tensor([True, False])).len() == 1


@pytest.mark.parametrize("column", [
  torch.tensor(1), torch.ones(2, dtype=torch.complex64),
  torch.ones(2, device="meta"), torch.ones(2).to_sparse(),
])
def test_invalid_numeric_column(column):
  rejects(lambda: dataset({PRIVATE: column}), "DATASET_")


@pytest.mark.parametrize("dtype", [
  torch.float16, torch.bfloat16, torch.float32, torch.float64,
  torch.int8, torch.int16, torch.int32, torch.int64, torch.uint8, torch.bool,
])
def test_supported_numeric_widths(dtype):
  assert dataset({"x": torch.ones(2, dtype=dtype)}).len() == 2


def test_vector_categorical_columns_remain_supported():
  values = torch.tensor([[1, 2], [3, 4]])
  ds = dataset({"tokens": values}, categoricals=["tokens"])
  assert torch.equal(ds.get_categorical("tokens").tensor(), values)


def test_inconsistent_numeric_and_string_rows():
  rejects(lambda: dataset({PRIVATE: torch.arange(2), "short": torch.arange(1)}),
          "DATASET_ROW_COUNT_MISMATCH")
  rejects(lambda: dataset({PRIVATE: torch.arange(2)}, {"short": string_column(["a"])}),
          "DATASET_ROW_COUNT_MISMATCH")


@pytest.mark.parametrize("mask", [
  torch.tensor(True), torch.tensor([True]), torch.ones(2, dtype=torch.int64),
  torch.zeros((2, 2), dtype=torch.bool), torch.empty((2, 0), dtype=torch.bool),
  torch.zeros(2, dtype=torch.bool, device="meta"), torch.ones(2, dtype=torch.bool).to_sparse(),
])
def test_invalid_null_masks(mask):
  rejects(lambda: dataset({PRIVATE: torch.arange(2)}, masks={PRIVATE: mask}), "DATASET_")


def test_invalid_metadata():
  rejects(lambda: dataset({PRIVATE: torch.arange(2)}, {PRIVATE: string_column(["a", "b"])}),
          "DATASET_METADATA_INVALID")
  rejects(lambda: dataset({"x": torch.arange(2)}, masks={PRIVATE: torch.zeros(2, dtype=torch.bool)}),
          "DATASET_METADATA_INVALID")
  rejects(lambda: dataset({"x": torch.arange(2)}, categoricals=[PRIVATE]), "DATASET_METADATA_INVALID")
  rejects(lambda: dataset({PRIVATE: torch.ones(2)}, categoricals=[PRIVATE]), "DATASET_METADATA_INVALID")


@pytest.mark.parametrize("mask", [
  torch.tensor(True), torch.tensor([True]), torch.ones(2, dtype=torch.int64),
  torch.tensor([[False, True], [False, False]]), torch.empty((2, 0), dtype=torch.bool),
])
@pytest.mark.parametrize("view", ["dataset", "string", "strings", "floats"])
def test_filter_checks_rank_type_and_length(mask, view):
  ds = dataset({"x": torch.ones(2)}, {"s": string_column(["a", "b"])})
  target = {"dataset": ds, "string": ds.get_string("s"), "strings": ds.strings(), "floats": ds.floats()}[view]
  rejects(lambda: target.filter(mask), "DATASET_MASK_INVALID")


@pytest.mark.parametrize("side", ["left", "right"])
@pytest.mark.parametrize("key", [torch.tensor([[1], [2]]), torch.tensor([1., 2.])])
def test_join_checks_key_rank_and_dtype(side, key):
  good = dataset({PRIVATE: torch.arange(2)})
  bad = dataset({PRIVATE: key})
  left, right = (bad, good) if side == "left" else (good, bad)
  rejects(lambda: left.join(right, PRIVATE, "inner"), "DATASET_JOIN_KEY_INVALID")


def test_noncontiguous_inputs_are_normalized():
  values = torch.arange(8).reshape(2, 4).T
  mask = torch.tensor([True, False] * 4)[::2]
  ds = dataset({"x": values}, masks={"x": mask})
  assert ds.tensors()["x"].is_contiguous()
  assert torch.equal(ds.filter(mask).tensors()["x"], values)
  assert ds.get_integer("x").is_null().is_contiguous()


@pytest.mark.parametrize("mutate", ["rows", "mask", "storage"])
def test_join_rechecks_aliased_tensors(mutate):
  key = torch.arange(2)
  mask = torch.zeros(2, dtype=torch.bool)
  ds = dataset({PRIVATE: key}, masks={PRIVATE: mask})
  other = dataset({PRIVATE: torch.arange(2)})
  if mutate == "rows":
    key.resize_(3)
  elif mutate == "mask":
    mask.resize_(1)
  else:
    mask.untyped_storage().resize_(0)
  rejects(lambda: ds.join(other, PRIVATE, "inner"), "DATASET_")


@pytest.mark.parametrize("operation", ["get", "eq", "starts_with", "hash", "filter"])
def test_string_reads_recheck_resized_byte_storage(operation):
  data = torch.tensor([97, 98], dtype=torch.uint8)
  col = StringColumn.from_raw(torch.tensor([0, 1, 2]), data)
  data.untyped_storage().resize_(0)
  calls = {
    "get": lambda: col.get(0), "eq": lambda: col.eq(PRIVATE),
    "starts_with": lambda: col.starts_with(PRIVATE), "hash": col.hash,
    "filter": lambda: col.filter(torch.tensor([True, False])),
  }
  rejects(calls[operation], "DATASET_STORAGE_INVALID")


def test_empty_dataset_and_empty_string_are_valid():
  assert dataset().filter(torch.empty(0, dtype=torch.bool)).len() == 0
  ds = dataset({"x": torch.empty(0)}, {"s": string_column([])})
  assert ds.filter(torch.empty(0, dtype=torch.bool)).len() == 0
  assert string_column([""]).get(0) == ""
  rejects(lambda: ds.filter(torch.empty((0, 0), dtype=torch.bool)), "DATASET_MASK_INVALID")


@pytest.mark.parametrize("offsets, data", [
  (torch.tensor([0, 1], device="meta"), torch.tensor([97], dtype=torch.uint8)),
  (torch.tensor([0, 1]), torch.ones(1, dtype=torch.uint8, device="meta")),
  (torch.tensor([0, 1]).to_sparse(), torch.tensor([97], dtype=torch.uint8)),
])
def test_string_construction_rejects_non_cpu_or_sparse_buffers(offsets, data):
  rejects(lambda: StringColumn.from_raw(offsets, data), "DATASET_TENSOR_INVALID")


def test_string_offsets_are_owned_and_noncontiguous_bytes_are_normalized():
  offsets = torch.tensor([0, 1, 2])
  data = torch.tensor([97, 0, 98, 0], dtype=torch.uint8)[::2]
  col = StringColumn.from_raw(offsets, data)
  offsets.fill_(1000000)
  assert col.get(0) == "a" and col.get(1) == "b"


def test_randomized_filters_preserve_rows_and_nulls():
  rng = random.Random(741)
  for _ in range(100):
    n = rng.randrange(30)
    texts = [f"row-{i}" for i in range(n)]
    mask = torch.tensor([rng.choice([True, False]) for _ in range(n)], dtype=torch.bool)
    nulls = torch.tensor([rng.choice([True, False]) for _ in range(n)], dtype=torch.bool)
    ds = dataset({"x": torch.arange(n)}, {"s": string_column(texts)}, {"x": nulls})
    out = ds.filter(mask)
    expected = [text for text, keep in zip(texts, mask.tolist()) if keep]
    assert [out.get_string("s").get(i) for i in range(out.len())] == expected
    assert torch.equal(out.tensors()["x"], torch.arange(n)[mask])
    assert torch.equal(out.get_integer("x").is_null(), nulls[mask])
