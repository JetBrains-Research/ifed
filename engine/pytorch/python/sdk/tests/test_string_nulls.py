from typing import Optional

import pytest
import torch
import ifed

from helpers import string_column
from ifed.builder.local import _native, _split
from ifed.player import dataset_columns

Dataset = torch.classes.ifed.Dataset
StringColumn = torch.classes.ifed.StringColumn


def nullable(values):
  return Dataset.create({}, {"s": string_column([v or "" for v in values])},
                        {"s": torch.tensor([v is None for v in values], dtype=torch.bool)}, [])


def values(column):
  return [column.get(i) for i in range(column.len())]


def test_null_empty_and_unknown_are_distinct():
  ds = nullable([None, "", "cat", "dog"])
  for col in [ds.get_string("s"), ds.strings().get("s")]:
    assert values(col) == [None, "", "cat", "dog"]
    assert col.is_null().tolist() == [True, False, False, False]
    cat = col.to_categorical(["", "cat"])
    assert cat.tensor().tolist() == [1, 2, 3, 0]
    assert cat.is_null().tolist() == [True, False, False, False]
    assert col.to_categorical(["cat"]).tensor().tolist() == [1, 0, 2, 0]
    assert col.unique(1) == ["", "cat", "dog"]
  assert string_column([""]).get(0) == ""
  assert string_column([""]).is_null().tolist() == [False]


@pytest.mark.parametrize("method, argument, expected", [
  ("eq", "", [False, True, False]),
  ("contains", "", [False, True, True]),
  ("starts_with", "", [False, True, True]),
  ("match", "^$", [False, True, False]),
  ("contains", "cat", [False, False, True]),
])
def test_predicates_never_match_null(method, argument, expected):
  col = nullable([None, "", "cat"]).get_string("s")
  assert getattr(col, method)(argument).tolist() == expected


def test_unique_counts_only_valid_rows_and_hash_preserves_nulls():
  col = nullable([None, "", None, "cat", ""]).get_string("s")
  assert col.unique(2) == [""]
  hashed = col.hash()
  assert hashed.is_null().tolist() == [True, False, True, False, False]
  assert hashed.tensor()[1].item() == string_column([""]).hash().tensor()[0].item()
  assert hashed.tensor()[3].item() == string_column(["cat"]).hash().tensor()[0].item()


def test_masks_survive_column_and_dataset_views_without_mutating_other_owners():
  original = string_column(["", "", "cat"])
  ds = Dataset.create({}, {"s": original}, {"s": torch.tensor([True, False, False])}, [])
  assert values(original) == ["", "", "cat"]
  mask = torch.tensor([True, True, False])
  columns = [ds.get_string("s").filter(mask), ds.filter(mask).get_string("s"),
             ds.select(["s"]).filter(mask).get_string("s"),
             ds.strings().select(["s"]).filter(mask).get("s")]
  for col in columns:
    assert values(col) == [None, ""]
    assert col.is_null().tolist() == [True, False]
    rebuilt = Dataset.create({}, {"s": col}, {}, [])
    assert rebuilt.get_string("s").is_null().tolist() == [True, False]
    assert rebuilt.join(nullable([""]), "s", "inner").len() == 1


@pytest.mark.parametrize("items", [[], [None, None], ["", ""]])
def test_empty_all_null_and_all_empty_columns(items):
  col = nullable(items).get_string("s")
  assert values(col) == items
  assert col.is_null().tolist() == [v is None for v in items]
  assert col.unique(1) == ([""] if "" in items else [])
  assert col.filter(torch.zeros(len(items), dtype=torch.bool)).len() == 0
  assert col.to_categorical([""]).tensor().tolist() == [1 if v is None else 2 for v in items]


@pytest.mark.parametrize("operation", [
  lambda c: c.get(0), lambda c: c.eq(""), lambda c: c.contains(""),
  lambda c: c.starts_with(""), lambda c: c.match(".*"), lambda c: c.unique(1),
  lambda c: c.hash(), lambda c: c.to_categorical([""]), lambda c: c.is_null(),
  lambda c: c.filter(torch.tensor([True, True])),
])
def test_mutated_null_mask_is_rejected_at_column_boundary(operation):
  mask = torch.tensor([True, False])
  col = Dataset.create({}, {"s": string_column(["", ""])}, {"s": mask}, []).get_string("s")
  mask.resize_(1)
  with pytest.raises(RuntimeError, match="DATASET_MASK_INVALID"):
    operation(col)


class OptionalStringReader(torch.nn.Module):
  def forward(self, col: StringColumn) -> Optional[str]:
    return col.get(0)


class RefinedStringReader(torch.nn.Module):
  def forward(self, col: StringColumn) -> int:
    value = col.get(0)
    if value is None:
      return -1
    return len(value)


def test_torchscript_optional_get_survives_serialization(tmp_path):
  for model, expected in [(OptionalStringReader(), [None, "", "cat"]),
                          (RefinedStringReader(), [-1, 0, 3])]:
    file = tmp_path / "model.pt"
    torch.jit.script(model).save(str(file))
    loaded = torch.jit.load(str(file))
    assert [loaded(nullable([v]).get_string("s")) for v in [None, "", "cat"]] == expected


class Labels(ifed.Dataset):
  label = ifed.String()


@pytest.mark.parametrize("mode", ["rows", "columns", "parquet"])
def test_python_materialization_preserves_null_empty_and_unicode(tmp_path, mode):
  expected = [None, "", "cat", "é\x00界"]
  rows = [{"label": v} for v in expected]
  if mode == "parquet":
    import pyarrow as pa
    import pyarrow.parquet as pq
    path = tmp_path / "labels.parquet"
    pq.write_table(pa.Table.from_pylist(rows), path)
    source = Labels.from_parquet(path)
  elif mode == "columns":
    source = Labels.from_columns(label=expected)
  else:
    source = Labels.from_rows(rows)
  columns, metadata = dataset_columns("Labels", source._source, Labels)
  ds = _native(*_split(columns, metadata), metadata)
  col = ds.get_string("label")
  assert values(col) == expected
  assert col.to_categorical(["", "cat"]).tensor().tolist() == [1, 2, 3, 0]


@pytest.mark.parametrize("items", [[None, None], ["", ""], ["", None]])
def test_in_memory_string_masks_are_emitted_only_when_needed(tmp_path, items):
  from ifed.player import _materialize_agent, _meta_from_schema
  from safetensors import safe_open

  rows = [{"label": value} for value in items]
  columns, metadata = dataset_columns("Labels", rows, Labels)
  assert ("null_columns" in metadata) == (None in items)
  assert values(_native(*_split(columns, metadata), metadata).get_string("label")) == items
  _materialize_agent({"Labels": rows}, str(tmp_path), {"Labels": _meta_from_schema(Labels)})
  with safe_open(tmp_path / "Labels.safetensors", framework="pt") as saved:
    assert saved.metadata() == metadata
    for name, tensor in columns.items():
      assert torch.equal(saved.get_tensor(name), tensor)


def test_null_does_not_disable_string_type_validation():
  rows = [{"label": None}, {"label": 42}]
  source = Labels.from_rows(rows)
  with pytest.raises(TypeError, match="expected string"):
    dataset_columns("Labels", source._source, Labels)
