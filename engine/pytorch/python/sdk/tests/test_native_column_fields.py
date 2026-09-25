import pytest
import torch

from helpers import string_column

Dataset = torch.classes.ifed.Dataset


def dataset(tensors, masks=None, categorical=False):
  return Dataset.create(tensors, {}, masks or {}, list(tensors) if categorical else [])


@pytest.mark.parametrize("kind,dtype", [
  ("floats", torch.float32), ("floats", torch.float64),
  ("integers", torch.int32), ("integers", torch.int64),
  ("booleans", torch.bool), ("categoricals", torch.int64),
])
@pytest.mark.parametrize("rows", [0, 3])
def test_fields_keep_shapes_order_and_nulls(kind, dtype, rows):
  tensors = {
    "b": torch.arange(rows).to(dtype),
    "a": torch.arange(rows * 2).reshape(rows, 2).to(dtype),
    "c": torch.arange(rows * 6).reshape(rows, 2, 3).transpose(1, 2).to(dtype),
    "empty": torch.empty(rows, 0, 2, dtype=dtype),
  }
  mask = torch.tensor([True, False, False][:rows], dtype=torch.bool)
  columns = getattr(dataset(tensors, {"a": mask, "empty": mask}, kind == "categoricals"), kind)()
  expected_dtype = torch.float32 if kind == "floats" else torch.bool if kind == "booleans" else torch.int64
  assert columns.names() == ["a", "b", "c", "empty"]
  assert columns.len() == rows
  for name, value in tensors.items():
    column = columns.get(name)
    assert column.name() == name
    torch.testing.assert_close(column.tensor(), value.to(expected_dtype))
    torch.testing.assert_close(column.is_null(), mask if name in ("a", "empty") else torch.zeros_like(mask))
  selected = columns.select(["c", "b", "empty", "a"])
  assert selected.names() == ["c", "b", "empty", "a"]
  expected = torch.cat([tensors["c"].flatten(1), tensors["b"].unsqueeze(1), tensors["a"]], 1).to(expected_dtype)
  torch.testing.assert_close(selected.tensors(), expected)
  expected_nulls = torch.cat([torch.zeros(rows, 7, dtype=torch.bool), mask[:, None].expand(rows, 2)], 1)
  torch.testing.assert_close(selected.is_null(), expected_nulls)
  keep = ~mask
  filtered = selected.filter(keep)
  assert filtered.len() == int(keep.sum())
  torch.testing.assert_close(filtered.tensors(), expected[keep])
  torch.testing.assert_close(filtered.is_null(), expected_nulls[keep])
  for name in selected.names():
    torch.testing.assert_close(filtered.get(name).tensor(), tensors[name][keep].to(expected_dtype))
    torch.testing.assert_close(filtered.get(name).is_null(), selected.get(name).is_null()[keep])


@pytest.mark.parametrize("kind", ["floats", "integers", "booleans", "categoricals"])
def test_empty_collections_keep_row_count_and_dtype(kind):
  raw = Dataset.create({}, {"text": string_column(["a", "b", "c"])}, {}, [])
  columns = getattr(raw, kind)()
  assert columns.names() == []
  assert columns.len() == 3
  assert columns.tensors().shape == (3, 0)
  expected_dtype = torch.float32 if kind == "floats" else torch.bool if kind == "booleans" else torch.int64
  assert columns.tensors().dtype == expected_dtype
  filtered = columns.select([]).filter(torch.tensor([True, False, True]))
  assert filtered.len() == 2
  assert filtered.tensors().shape == filtered.is_null().shape == (2, 0)


def test_original_regression_and_lazy_field_access():
  vector = torch.tensor([[1., 2.], [3., 4.]])
  raw = dataset({"a": vector, "b": torch.tensor([10., 20.])})
  columns = raw.floats()
  torch.testing.assert_close(columns.get("a").tensor(), vector)
  torch.testing.assert_close(columns.get("b").tensor(), torch.tensor([10., 20.]))
  assert columns.get("a").tensor().data_ptr() == vector.data_ptr()
  matrix = columns.tensors()
  torch.testing.assert_close(matrix, torch.tensor([[1., 2., 10.], [3., 4., 20.]]))
  matrix.zero_()
  torch.testing.assert_close(columns.get("a").tensor(), torch.tensor([[1., 2.], [3., 4.]]))
  empty = columns.select([]).filter(torch.tensor([False, True]))
  assert empty.len() == 1 and empty.tensors().shape == (1, 0)


def test_concat_preserves_fields_masks_and_order():
  mask = torch.tensor([False, True])
  left = dataset({"a": torch.tensor([[1., 2.], [3., 4.]])}, {"a": mask}).floats()
  right = dataset({"a": torch.ones(2, 2, 3), "z": torch.tensor([10., 20.])}).floats()
  result = left.concat(right)
  assert result.names() == ["a", "a_right", "z"]
  torch.testing.assert_close(result.get("a").tensor(), left.get("a").tensor())
  torch.testing.assert_close(result.get("a_right").tensor(), right.get("a").tensor())
  torch.testing.assert_close(result.get("a").is_null(), mask)
  torch.testing.assert_close(result.get("a_right").is_null(), torch.zeros(2, dtype=torch.bool))
  torch.testing.assert_close(result.tensors(), torch.cat([left.tensors(), right.tensors()], 1))
  torch.testing.assert_close(result.is_null(), torch.cat([left.is_null(), right.is_null()], 1))
  torch.testing.assert_close(left.select([]).concat(left).tensors(), left.tensors())
  with pytest.raises(RuntimeError, match="row count mismatch"):
    left.concat(right.filter(torch.tensor([True, False])))


@pytest.mark.parametrize("left_names,right_names", [
  (["a", "a_right"], ["a"]), (["a"], ["a", "a_right"]),
])
def test_concat_rejects_ambiguous_suffix(left_names, right_names):
  left = dataset({n: torch.ones(2) for n in left_names}).floats()
  right = dataset({n: torch.ones(2) for n in right_names}).floats()
  with pytest.raises(RuntimeError, match="DATASET_COLUMN_DUPLICATE"):
    left.concat(right)


def test_select_rejects_duplicate_or_missing_names():
  columns = dataset({"a": torch.ones(2, 3)}).floats()
  with pytest.raises(RuntimeError, match="DATASET_COLUMN_DUPLICATE"):
    columns.select(["a", "a"])
  with pytest.raises(RuntimeError, match="Column not found"):
    columns.select(["missing"])


@pytest.mark.parametrize("shape", [(3,), (3, 2), (3, 2, 2), (0, 2), (3, 0)])
def test_conversions_preserve_complete_fields(shape):
  value = torch.ones(shape, dtype=torch.bool)
  if shape[0]:
    value[0] = False
  mask = torch.tensor([False, True, False][:shape[0]], dtype=torch.bool)
  columns = dataset({"a": value}, {"a": mask}).booleans()
  signed = columns.to_signed()
  expected = value.long() * 2 - 1
  expected[mask] = 0
  torch.testing.assert_close(signed.get("a").tensor(), expected)
  torch.testing.assert_close(columns.get("a").to_signed().tensor(), expected)
  torch.testing.assert_close(signed.to_floats().get("a").tensor(), expected.float())
  torch.testing.assert_close(signed.get("a").to_float().tensor(), expected.float())
  torch.testing.assert_close(signed.to_floats().get("a").is_null(), mask)


@pytest.mark.parametrize("shape", [(3, 2), (3, 1, 2)])
def test_float_operations_ignore_whole_null_rows(shape):
  values = torch.tensor([1., 2., 100., 200., 3., float("nan")]).reshape(shape)
  mask = torch.tensor([False, True, False])
  column = dataset({"a": values}, {"a": mask}).floats().get("a")
  assert column.min() == 1. and column.max() == 3.
  assert column.percentile(50.) == 2. and column.iqr() == 1.
  result = column.robust_scale(1., 2., 10.)
  scaled = 2 * (values - 1.)
  expected = scaled / torch.sqrt(1. + (scaled / 10.).square())
  expected[mask] = 0
  expected[torch.isnan(values)] = 0
  torch.testing.assert_close(result.tensor(), expected)
  torch.testing.assert_close(result.is_null(), mask)


def scripted_fields(raw: Dataset):
  columns = raw.floats().select(["b", "a"]).filter(torch.tensor([True, False]))
  combined = columns.concat(raw.integers().to_floats().filter(torch.tensor([True, False])))
  return combined.get("a").tensor(), combined.tensors(), combined.is_null(), combined.names()


def test_torchscript_round_trip(tmp_path):
  raw = dataset({"a": torch.tensor([[1., 2.], [3., 4.]]),
                 "b": torch.tensor([10., 20.]), "i": torch.tensor([7, 8])},
                {"a": torch.tensor([True, False])})
  compiled = torch.jit.script(scripted_fields)
  path = str(tmp_path / "fields.pt")
  torch.jit.save(compiled, path)
  result = torch.jit.load(path)(raw)
  torch.testing.assert_close(result[0], torch.tensor([[1., 2.]]))
  torch.testing.assert_close(result[1], torch.tensor([[10., 1., 2., 7.]]))
  torch.testing.assert_close(result[2], torch.tensor([[False, True, True, False]]))
  assert result[3] == ["b", "a", "i"]


@pytest.mark.parametrize("operation", [
  lambda c: c.tensors(), lambda c: c.is_null(), lambda c: c.get("a"),
  lambda c: c.select(["a"]), lambda c: c.filter(torch.tensor([True, False])),
  lambda c: c.concat(c), lambda c: str(c),
])
def test_operations_reject_shrunken_storage(operation):
  values = torch.ones(2, 3)
  columns = dataset({"a": values}).floats()
  values.untyped_storage().resize_(0)
  with pytest.raises(RuntimeError, match="DATASET_STORAGE_INVALID"):
    operation(columns)


def test_operations_revalidate_aliased_masks_and_rows():
  values = torch.ones(2, 3)
  mask = torch.zeros(2, dtype=torch.bool)
  columns = dataset({"a": values}, {"a": mask}).floats()
  mask.resize_(1)
  with pytest.raises(RuntimeError, match="DATASET_MASK_INVALID"):
    columns.get("a")
  columns = dataset({"a": values}).floats()
  values.resize_(1, 6)
  with pytest.raises(RuntimeError, match="DATASET_ROW_COUNT_MISMATCH"):
    columns.tensors()


def test_display_renders_whole_fields():
  raw = dataset({"a": torch.tensor([[1., 2.], [3., 4.]]), "b": torch.ones(2, 1, 2)})
  for value in [raw, raw.floats(), raw.floats().get("a")]:
    assert "[1.0, 2.0]" in str(value)
  assert "[[1.0, 1.0]]" in str(raw.floats())


def test_display_bounds_large_multidimensional_fields():
  raw = dataset({"a": torch.ones(1, 6, 6, 6, 6, 6)})
  rendered = str(raw.floats())
  assert "..." in rendered
  assert len(rendered) < 1000


@pytest.mark.parametrize("dtype,getter", [
  (torch.float32, "get_float"), (torch.int64, "get_integer"),
  (torch.bool, "get_boolean"), (torch.int64, "get_categorical"),
])
@pytest.mark.parametrize("has_nulls", [False, True])
def test_direct_getters_return_row_masks(dtype, getter, has_nulls):
  mask = torch.tensor([False, True])
  raw = dataset({"a": torch.ones(2, 3, 4, dtype=dtype)}, {"a": mask} if has_nulls else {})
  column = getattr(raw, getter)("a")
  assert column.tensor().shape == (2, 3, 4)
  torch.testing.assert_close(column.is_null(), mask if has_nulls else torch.zeros_like(mask))
