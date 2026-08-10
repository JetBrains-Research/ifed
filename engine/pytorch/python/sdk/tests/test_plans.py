import os
import subprocess
import sys
import tempfile
import inspect
import textwrap

import torch

from ifed_native import get_library
get_library()

Dataset = torch.classes.ifed.Dataset
StringColumn = torch.classes.ifed.StringColumn


def _ds(tensors=None, strings=None, null_masks=None, categoricals=None):
  cat_list = list(categoricals) if categoricals else []
  return Dataset.create(tensors or {}, strings or {}, null_masks or {}, cat_list)


def _sc(values: list[str]):
  encoded = [v.encode("utf-8") for v in values]
  offsets = [0]
  for b in encoded:
    offsets.append(offsets[-1] + len(b))
  flat = b"".join(encoded)
  return StringColumn.from_raw(
    torch.tensor(offsets, dtype=torch.int64),
    torch.frombuffer(bytearray(flat), dtype=torch.uint8).clone() if flat else torch.empty(0, dtype=torch.uint8),
  )


# --- Dataset ---

def test_dataset_len():
  ds = _ds({"x": torch.tensor([1.0, 2.0, 3.0])})
  assert ds.len() == 3


def test_dataset_float_col():
  ds = _ds({"x": torch.tensor([1.0, 2.0])})
  col = ds.get_float("x")
  assert torch.equal(col.tensor(), torch.tensor([1.0, 2.0]))


def test_dataset_tensors():
  ds = _ds({"a": torch.tensor([1.0]), "b": torch.tensor([2.0])})
  t = ds.tensors()
  assert "a" in t and "b" in t


def test_dataset_filter():
  ds = _ds({"x": torch.tensor([1.0, 2.0, 3.0]), "y": torch.tensor([4.0, 5.0, 6.0])})
  filtered = ds.filter(torch.tensor([True, False, True]))
  assert filtered.len() == 2
  assert torch.equal(filtered.get_float("x").tensor(), torch.tensor([1.0, 3.0]))
  assert torch.equal(filtered.get_float("y").tensor(), torch.tensor([4.0, 6.0]))


def test_dataset_filter_with_strings():
  ds = _ds(
    {"x": torch.tensor([1.0, 2.0, 3.0])},
    {"s": _sc(["a", "b", "c"])},
  )
  filtered = ds.filter(torch.tensor([True, False, True]))
  assert filtered.len() == 2
  sc = filtered.get_string("s")
  assert sc.get(0) == "a"
  assert sc.get(1) == "c"


# --- StringColumn ---

def test_string_column_len():
  sc = _sc(["cat", "dog", "fish"])
  assert sc.len() == 3


def test_string_column_get():
  sc = _sc(["hello", "world"])
  assert sc.get(0) == "hello"
  assert sc.get(1) == "world"


def test_string_column_eq():
  sc = _sc(["a", "b", "a"])
  result = sc.eq("a")
  assert torch.equal(result, torch.tensor([True, False, True]))


def test_string_column_contains():
  sc = _sc(["hello world", "foo", "world bar"])
  assert torch.equal(sc.contains("world"), torch.tensor([True, False, True]))


def test_string_column_starts_with():
  sc = _sc(["prefix_yes", "no_prefix", "prefix_also"])
  assert torch.equal(sc.starts_with("prefix"), torch.tensor([True, False, True]))


def test_string_column_match():
  sc = _sc(["hello123", "world", "test456", ""])
  assert torch.equal(sc.match(r"\d+"), torch.tensor([True, False, True, False]))


def test_string_column_match_full():
  sc = _sc(["abc", "ABC", "aBc"])
  assert torch.equal(sc.match(r"^[a-z]+$"), torch.tensor([True, False, False]))


def test_string_column_to_categorical():
  sc = _sc(["cat", "dog", "fish", "cat"])
  col = sc.to_categorical(["cat", "dog", "fish"])
  assert col.tensor().dtype == torch.int64
  assert torch.equal(col.tensor(), torch.tensor([2, 3, 4, 2]))
  assert not col.is_null().any().item()


def test_string_column_to_categorical_unknown():
  sc = _sc(["cat", "unknown", "dog"])
  col = sc.to_categorical(["cat", "dog"])
  assert torch.equal(col.tensor(), torch.tensor([2, 0, 3]))


def test_string_column_to_categorical_null():
  sc = _sc(["cat", "", "dog"])
  col = sc.to_categorical(["cat", "dog"])
  assert torch.equal(col.tensor(), torch.tensor([2, 1, 3]))
  assert col.is_null().any()
  assert torch.equal(col.is_null(), torch.tensor([False, True, False]))


def test_string_column_filter():
  sc = _sc(["a", "b", "c"])
  filtered = sc.filter(torch.tensor([True, False, True]))
  assert filtered.len() == 2
  assert filtered.get(0) == "a"
  assert filtered.get(1) == "c"


# --- batch getters ---

def test_floats_returns_float_columns():
  ds = _ds({"a": torch.tensor([1.0, 2.0]), "b": torch.tensor([3.0, 4.0]), "i": torch.tensor([5, 6])})
  col = ds.floats()
  assert col.tensors().dtype == torch.float32
  assert col.tensors().shape == (2, 2)
  assert torch.equal(col.tensors(), torch.tensor([[1.0, 3.0], [2.0, 4.0]]))


def test_floats_has_nulls():
  ds = _ds(
    {"x": torch.tensor([1.0, 2.0, 3.0])},
    null_masks={"x": torch.tensor([False, True, False])},
  )
  col = ds.floats()
  assert col.is_null().any()
  assert torch.equal(col.is_null(), torch.tensor([[False], [True], [False]]))
  assert col.tensors()[0, 0] == 1.0
  assert col.tensors()[2, 0] == 3.0


def test_integers_excludes_categoricals():
  ds = _ds(
    {"age": torch.tensor([25, 30], dtype=torch.int64), "group": torch.tensor([1, 2], dtype=torch.int64)},
    categoricals=["group"],
  )
  col = ds.integers()
  assert col.tensors().shape == (2, 1)
  assert col.tensors().dtype == torch.int64
  assert torch.equal(col.tensors(), torch.tensor([[25], [30]], dtype=torch.int64))


def test_integers_has_nulls():
  ds = _ds(
    {"x": torch.tensor([10, 20, 30], dtype=torch.int64)},
    null_masks={"x": torch.tensor([False, True, False])},
  )
  col = ds.integers()
  assert col.is_null().any()
  assert col.is_null()[1, 0].item()


def test_categoricals_returns_int64():
  ds = _ds(
    {"age": torch.tensor([25, 30], dtype=torch.int64), "group": torch.tensor([1, 2], dtype=torch.int64)},
    categoricals=["group"],
  )
  col = ds.categoricals()
  assert col.tensors().dtype == torch.int64
  assert col.tensors().shape == (2, 1)
  assert torch.equal(col.tensors(), torch.tensor([[1], [2]]))


def test_booleans_returns_bool():
  ds = _ds({"flag": torch.tensor([True, False, True]), "x": torch.tensor([1.0, 2.0, 3.0])})
  col = ds.booleans()
  assert col.tensors().dtype == torch.bool
  assert col.tensors().shape == (3, 1)
  assert torch.equal(col.tensors(), torch.tensor([[True], [False], [True]]))


def test_booleans_has_nulls():
  ds = _ds(
    {"flag": torch.tensor([True, False, True])},
    null_masks={"flag": torch.tensor([False, True, False])},
  )
  col = ds.booleans()
  assert col.is_null().any()
  assert col.tensors()[0, 0] == 1.0
  assert col.is_null()[1, 0].item()
  assert col.tensors()[2, 0] == 1.0


def test_to_signed():
  col = _ds({"f": torch.tensor([True, False, True])}).booleans().to_signed()
  assert col.tensors().dtype == torch.int64
  assert torch.equal(col.tensors(), torch.tensor([[1, -1, 1]]).T)


def test_to_signed_with_nulls():
  ds = _ds(
    {"f": torch.tensor([True, False, True])},
    null_masks={"f": torch.tensor([False, True, False])},
  )
  col = ds.booleans().to_signed()
  assert torch.equal(col.tensors(), torch.tensor([[1, 0, 1]]).T)
  assert col.is_null().any()
  assert col.is_null()[1, 0].item()


def test_batch_getters_empty_when_no_matching_columns():
  ds = _ds({"x": torch.tensor([1.0, 2.0])})
  assert ds.integers().tensors().shape == (2, 0)
  assert ds.booleans().tensors().shape == (2, 0)
  assert ds.categoricals().tensors().shape == (2, 0)


def test_batch_getters_sorted_by_name():
  ds = _ds({"z": torch.tensor([3.0]), "a": torch.tensor([1.0]), "m": torch.tensor([2.0])})
  assert torch.equal(ds.floats().tensors(), torch.tensor([[1.0, 2.0, 3.0]]))


def test_filter_preserves_categoricals():
  ds = _ds(
    {"x": torch.tensor([1.0, 2.0, 3.0]), "g": torch.tensor([10, 20, 30], dtype=torch.int64)},
    categoricals=["g"],
  )
  filtered = ds.filter(torch.tensor([True, False, True]))
  col = filtered.categoricals()
  assert col.tensors().shape == (2, 1)
  assert torch.equal(col.tensors(), torch.tensor([[10], [30]]))


def test_filter_preserves_null_masks():
  ds = _ds(
    {"x": torch.tensor([1.0, 2.0, 3.0])},
    null_masks={"x": torch.tensor([False, True, True])},
  )
  filtered = ds.filter(torch.tensor([True, False, True]))
  col = filtered.get_float("x")
  assert col.is_null().any()
  assert torch.equal(col.is_null(), torch.tensor([False, True]))


def test_select_keeps_listed_columns():
  ds = _ds({"a": torch.tensor([1.0]), "b": torch.tensor([2.0]), "c": torch.tensor([3.0])})
  sub = ds.select(["a", "c"])
  t = sub.tensors()
  assert "a" in t and "c" in t and "b" not in t


def test_select_preserves_categoricals():
  ds = _ds(
    {"x": torch.tensor([1.0]), "g": torch.tensor([1], dtype=torch.int64)},
    categoricals=["g"],
  )
  sub = ds.select(["g"])
  assert sub.categoricals().tensors().shape == (1, 1)


def test_select_preserves_null_masks():
  ds = _ds(
    {"x": torch.tensor([1.0, 2.0]), "y": torch.tensor([3.0, 4.0])},
    null_masks={"x": torch.tensor([True, False])},
  )
  sub = ds.select(["x"])
  assert sub.get_float("x").is_null().any()


def test_select_with_strings():
  ds = _ds(
    {"x": torch.tensor([1.0, 2.0])},
    {"s": _sc(["a", "b"])},
  )
  sub = ds.select(["s"])
  assert sub.get_string("s").get(0) == "a"
  assert sub.len() == 2


def test_string_columns_filter():
  ds = _ds(
    {"x": torch.tensor([1.0, 2.0, 3.0])},
    {"s": _sc(["a", "b", "c"]), "t": _sc(["x", "y", "z"])},
  )
  cols = ds.strings().filter(torch.tensor([True, False, True]))
  assert cols.get("s").get(0) == "a"
  assert cols.get("s").get(1) == "c"
  assert cols.get("t").get(0) == "x"
  assert cols.get("t").len() == 2


def test_float_columns_select():
  ds = _ds({"a": torch.tensor([1.0]), "b": torch.tensor([2.0]), "c": torch.tensor([3.0])})
  col = ds.floats().select(["a", "c"])
  assert col.names() == ["a", "c"]
  assert col.tensors().shape == (1, 2)


def test_float_columns_filter():
  ds = _ds({"x": torch.tensor([1.0, 2.0, 3.0]), "y": torch.tensor([4.0, 5.0, 6.0])})
  col = ds.floats().filter(torch.tensor([True, False, True]))
  assert col.len() == 2
  assert col.tensors().shape == (2, 2)


def test_string_columns_select():
  ds = _ds({}, {"a": _sc(["x", "y"]), "b": _sc(["p", "q"])})
  col = ds.strings().select(["b"])
  assert col.names() == ["b"]
  assert col.get("b").get(0) == "p"


def test_dataset_strings_returns_all():
  ds = _ds({}, {"a": _sc(["x"]), "b": _sc(["y"])})
  cols = ds.strings()
  assert len(cols.names()) == 2


def test_singular_column_len():
  ds = _ds({"x": torch.tensor([1.0, 2.0, 3.0])})
  assert ds.get_float("x").len() == 3


def test_plural_column_len():
  ds = _ds({"x": torch.tensor([1.0, 2.0, 3.0]), "y": torch.tensor([4.0, 5.0, 6.0])})
  assert ds.floats().len() == 3


# --- typed column accessors ---

def test_individual_get_float():
  ds = _ds({"x": torch.tensor([1.0, 2.0]), "i": torch.tensor([3, 4])})
  col = ds.get_float("x")
  assert torch.equal(col.tensor(), torch.tensor([1.0, 2.0]))
  assert col.name() == "x"


def test_individual_get_integer():
  ds = _ds({"x": torch.tensor([1.0]), "i": torch.tensor([3, 4], dtype=torch.int64)})
  col = ds.get_integer("i")
  assert torch.equal(col.tensor(), torch.tensor([3, 4], dtype=torch.int64))


def test_individual_get_boolean():
  ds = _ds({"x": torch.tensor([1.0]), "flag": torch.tensor([True, False])})
  col = ds.get_boolean("flag")
  assert torch.equal(col.tensor(), torch.tensor([True, False]))


def test_individual_get_categorical():
  ds = _ds({"g": torch.tensor([1, 2], dtype=torch.int64)}, categoricals=["g"])
  col = ds.get_categorical("g")
  assert torch.equal(col.tensor(), torch.tensor([1, 2], dtype=torch.int64))


# --- typed column names ---

def test_typed_column_names():
  ds = _ds({"b": torch.tensor([1.0]), "a": torch.tensor([2.0])})
  assert ds.floats().names() == ["a", "b"]


# --- robust_scale ---

def test_robust_scale_basic():
  ds = _ds({"x": torch.tensor([1.0, 2.0, 3.0, 4.0, 5.0])})
  col = ds.get_float("x").robust_scale(3.0, 1.0, 3.0)
  v = col.tensor()
  expected = torch.tensor([-2.0, -1.0, 0.0, 1.0, 2.0])
  expected = expected / torch.sqrt(1 + (expected / 3.0) ** 2)
  assert torch.allclose(v.squeeze(), expected, atol=1e-5)


def test_robust_scale_nulls_to_zero():
  ds = _ds(
    {"x": torch.tensor([1.0, 2.0, 3.0])},
    null_masks={"x": torch.tensor([False, True, False])},
  )
  col = ds.get_float("x").robust_scale(2.0, 1.0, 3.0)
  assert col.tensor()[1].item() == 0.0
  assert col.is_null().any()


def test_robust_scale_nan_inf_to_zero():
  ds = _ds({"x": torch.tensor([1.0, float('nan'), float('inf'), float('-inf'), 2.0])})
  col = ds.get_float("x").robust_scale(1.5, 1.0, 3.0)
  v = col.tensor().squeeze()
  assert v[1].item() == 0.0
  assert v[2].item() == 0.0
  assert v[3].item() == 0.0
  assert v[0].item() != 0.0
  assert v[4].item() != 0.0


def test_robust_scale_clip_radius():
  ds = _ds({"x": torch.tensor([100.0])})
  col3 = ds.get_float("x").robust_scale(0.0, 1.0, 3.0)
  col1 = ds.get_float("x").robust_scale(0.0, 1.0, 1.0)
  assert abs(col3.tensor().item()) < 3.1
  assert abs(col1.tensor().item()) < 1.1


# --- to_float / to_floats ---

def test_integer_column_to_float():
  ds = _ds({"x": torch.tensor([1, 2, 3], dtype=torch.int64)})
  col = ds.get_integer("x").to_float()
  assert col.tensor().dtype == torch.float32
  assert torch.equal(col.tensor(), torch.tensor([1.0, 2.0, 3.0]))
  assert col.name() == "x"


def test_integer_column_to_float_preserves_nulls():
  ds = _ds(
    {"x": torch.tensor([1, 2, 3], dtype=torch.int64)},
    null_masks={"x": torch.tensor([False, True, False])},
  )
  col = ds.get_integer("x").to_float()
  assert col.is_null()[1].item()


def test_integer_columns_to_floats():
  ds = _ds({"a": torch.tensor([1, 2], dtype=torch.int64), "b": torch.tensor([3, 4], dtype=torch.int64)})
  fc = ds.integers().to_floats()
  assert fc.tensors().dtype == torch.float32
  assert fc.names() == ["a", "b"]


def test_to_float_enables_percentile():
  ds = _ds({"x": torch.tensor([10, 20, 30, 40, 50], dtype=torch.int64)})
  p = ds.get_integer("x").to_float().percentile(50.0)
  assert p == 30.0


def test_to_float_enables_robust_scale():
  ds = _ds({"x": torch.tensor([1, 2, 3, 4, 5], dtype=torch.int64)})
  col = ds.get_integer("x").to_float().robust_scale(3.0, 1.0, 3.0)
  assert col.tensor()[2].item() == 0.0


# --- min / max ---

def test_float_column_min():
  ds = _ds({"x": torch.tensor([3.0, 1.0, 2.0])})
  assert ds.get_float("x").min() == 1.0


def test_float_column_max():
  ds = _ds({"x": torch.tensor([3.0, 1.0, 2.0])})
  assert ds.get_float("x").max() == 3.0


def test_float_column_min_ignores_nan_inf():
  ds = _ds({"x": torch.tensor([float('nan'), 5.0, float('inf'), 1.0])})
  assert ds.get_float("x").min() == 1.0


def test_float_column_max_ignores_nan_inf():
  ds = _ds({"x": torch.tensor([float('nan'), 5.0, float('-inf'), 10.0])})
  assert ds.get_float("x").max() == 10.0


def test_float_column_min_ignores_nulls():
  ds = _ds(
    {"x": torch.tensor([3.0, 1.0, 2.0])},
    null_masks={"x": torch.tensor([False, True, False])},
  )
  assert ds.get_float("x").min() == 2.0


# --- unique with min_count ---

def test_string_column_unique_min_count():
  sc = _sc(["a", "b", "a", "c", "a", "b"])
  result = sc.unique(2)
  assert "a" in result and "b" in result
  assert "c" not in result


def test_string_column_unique_default():
  sc = _sc(["x", "y", "x"])
  result = sc.unique(1)
  assert sorted(result) == ["x", "y"]


# --- concat ---

def test_float_columns_concat():
  ds = _ds({"a": torch.tensor([1.0, 2.0]), "b": torch.tensor([3.0, 4.0]), "i": torch.tensor([5, 6])})
  combined = ds.floats().concat(ds.integers().to_floats())
  assert combined.len() == 2
  assert len(combined.names()) == 3


def test_concat_preserves_names():
  left = _ds({"x": torch.tensor([1.0])})
  right = _ds({"y": torch.tensor([2.0])})
  combined = left.floats().concat(right.floats())
  assert "x" in combined.names() and "y" in combined.names()


def test_concat_row_mismatch_error():
  import pytest
  left = _ds({"x": torch.tensor([1.0, 2.0])})
  right = _ds({"y": torch.tensor([1.0, 2.0, 3.0])})
  with pytest.raises(RuntimeError):
    left.floats().concat(right.floats())


def test_concat_with_nulls():
  left = _ds({"x": torch.tensor([1.0, 2.0])})
  right = _ds(
    {"y": torch.tensor([3.0, 4.0])},
    null_masks={"y": torch.tensor([False, True])},
  )
  combined = left.floats().concat(right.floats())
  assert combined.is_null().any()


# --- hash ---

def test_string_column_hash_deterministic():
  sc = _sc(["hello", "world", "hello"])
  h = sc.hash()
  assert h.tensor()[0].item() == h.tensor()[2].item()


def test_string_column_hash_different():
  sc = _sc(["aaa", "bbb"])
  h = sc.hash()
  assert h.tensor()[0].item() != h.tensor()[1].item()


# --- join ---

def test_join_inner_int_key():
  left = _ds({"key": torch.tensor([1, 2, 3], dtype=torch.int64), "a": torch.tensor([10.0, 20.0, 30.0])})
  right = _ds({"key": torch.tensor([2, 3, 4], dtype=torch.int64), "b": torch.tensor([200.0, 300.0, 400.0])})
  merged = left.join(right, "key", "inner")
  assert merged.len() == 2
  keys = merged.get_integer("key").tensor()
  assert set(keys.tolist()) == {2, 3}


def test_join_inner_string_key():
  left = _ds({"a": torch.tensor([1.0, 2.0])}, {"key": _sc(["x", "y"])})
  right = _ds({"b": torch.tensor([10.0, 20.0])}, {"key": _sc(["y", "z"])})
  merged = left.join(right, "key", "inner")
  assert merged.len() == 1


def test_join_inner_unmatched_excluded():
  left = _ds({"key": torch.tensor([1, 2], dtype=torch.int64), "a": torch.tensor([10.0, 20.0])})
  right = _ds({"key": torch.tensor([3, 4], dtype=torch.int64), "b": torch.tensor([30.0, 40.0])})
  merged = left.join(right, "key", "inner")
  assert merged.len() == 0


def test_join_left():
  left = _ds({"key": torch.tensor([1, 2, 3], dtype=torch.int64), "a": torch.tensor([10.0, 20.0, 30.0])})
  right = _ds({"key": torch.tensor([2, 4], dtype=torch.int64), "b": torch.tensor([200.0, 400.0])})
  merged = left.join(right, "key", "left")
  assert merged.len() == 3
  b = merged.get_float("b")
  assert b.is_null().any()


def test_join_right():
  left = _ds({"key": torch.tensor([1, 2], dtype=torch.int64), "a": torch.tensor([10.0, 20.0])})
  right = _ds({"key": torch.tensor([2, 3, 4], dtype=torch.int64), "b": torch.tensor([200.0, 300.0, 400.0])})
  merged = left.join(right, "key", "right")
  assert merged.len() == 3
  a = merged.get_float("a")
  assert a.is_null().any()


def test_join_outer():
  left = _ds({"key": torch.tensor([1, 2], dtype=torch.int64), "a": torch.tensor([10.0, 20.0])})
  right = _ds({"key": torch.tensor([2, 3], dtype=torch.int64), "b": torch.tensor([200.0, 300.0])})
  merged = left.join(right, "key", "outer")
  assert merged.len() == 3
  a = merged.get_float("a")
  b = merged.get_float("b")
  assert a.is_null().any()
  assert b.is_null().any()


def test_join_column_collision_adds_right_suffix():
  left = _ds({"key": torch.tensor([1], dtype=torch.int64), "x": torch.tensor([1.0])})
  right = _ds({"key": torch.tensor([1], dtype=torch.int64), "x": torch.tensor([2.0])})
  joined = left.join(right, "key", "inner")
  assert torch.equal(joined.tensors()["x"], torch.tensor([1.0]))
  assert torch.equal(joined.tensors()["x_right"], torch.tensor([2.0]))


def test_join_invalid_column_name():
  left = _ds({"key": torch.tensor([1], dtype=torch.int64)})
  right = _ds({"key": torch.tensor([1], dtype=torch.int64)})
  import pytest
  with pytest.raises(RuntimeError):
    left.join(right, "nonexistent", "inner")


def test_join_invalid_how():
  left = _ds({"key": torch.tensor([1], dtype=torch.int64)})
  right = _ds({"key": torch.tensor([1], dtype=torch.int64)})
  import pytest
  with pytest.raises(RuntimeError):
    left.join(right, "key", "cross")


def test_join_preserves_categoricals():
  left = _ds(
    {"key": torch.tensor([1, 2], dtype=torch.int64), "g": torch.tensor([10, 20], dtype=torch.int64)},
    categoricals=["g"],
  )
  right = _ds({"key": torch.tensor([1, 2], dtype=torch.int64), "b": torch.tensor([100.0, 200.0])})
  merged = left.join(right, "key", "inner")
  assert merged.categoricals().len() == 2


def test_join_different_key_names():
  left = _ds({"id": torch.tensor([1, 2, 3], dtype=torch.int64), "a": torch.tensor([10.0, 20.0, 30.0])})
  right = _ds({"uid": torch.tensor([2, 3], dtype=torch.int64), "b": torch.tensor([200.0, 300.0])})
  merged = left.join_on(right, "id", "uid", "inner")
  assert merged.len() == 2
  assert "a" in merged.tensors()
  assert "b" in merged.tensors()


def test_join_outer_string_columns_unmatched_empty():
  left = _ds({"key": torch.tensor([1, 2], dtype=torch.int64)}, {"s": _sc(["a", "b"])})
  right = _ds({"key": torch.tensor([2, 3], dtype=torch.int64)}, {"t": _sc(["y", "z"])})
  merged = left.join(right, "key", "outer")
  assert merged.len() == 3
  s = merged.get_string("s")
  t = merged.get_string("t")
  assert [s.get(i) for i in range(3)] == ["a", "b", ""]
  assert [t.get(i) for i in range(3)] == ["", "y", "z"]


# --- error / edge cases ---

def test_get_float_invalid_name():
  import pytest
  ds = _ds({"x": torch.tensor([1.0])})
  with pytest.raises(RuntimeError):
    ds.get_float("nonexistent")


def test_get_string_invalid_name():
  import pytest
  ds = _ds({}, {"s": _sc(["a"])})
  with pytest.raises(RuntimeError):
    ds.get_string("nonexistent")


def test_filter_non_bool_mask():
  import pytest
  ds = _ds({"x": torch.tensor([1.0, 2.0])})
  with pytest.raises(RuntimeError):
    ds.filter(torch.tensor([1, 0]))


def test_robust_scale_negative_clip_radius():
  import pytest
  ds = _ds({"x": torch.tensor([1.0])})
  with pytest.raises(RuntimeError):
    ds.get_float("x").robust_scale(0.0, 1.0, -1.0)


def test_plural_get_invalid_name():
  import pytest
  ds = _ds({"a": torch.tensor([1.0]), "b": torch.tensor([2.0])})
  with pytest.raises(RuntimeError):
    ds.floats().get("nonexistent")


def test_string_column_get_out_of_range():
  import pytest
  sc = _sc(["a", "b"])
  with pytest.raises(RuntimeError):
    sc.get(5)


# --- show / __str__ ---

FIXTURES = os.path.join(os.path.dirname(__file__), "fixtures")


def _fixture(name: str) -> str:
  with open(os.path.join(FIXTURES, name)) as f:
    return f.read()


def test_tensor_column_str_short():
  s = _ds({"x": torch.tensor([1.5, 2.0, 3.5])}).get_float("x").__str__()
  assert s == _fixture("tensor_col_short.txt")


def test_tensor_column_str_truncated():
  s = _ds({"x": torch.tensor([float(i) for i in range(12)])}).get_float("x").__str__()
  assert s == _fixture("tensor_col_truncated.txt")


def test_tensor_column_str_2d():
  ds = _ds({"a": torch.tensor([1.0, 2.0, 3.0]), "b": torch.tensor([4.0, 5.0, 6.0]), "i": torch.tensor([7, 8, 9])})
  s = ds.floats().__str__()
  assert s == _fixture("tensor_col_2d.txt")


def test_string_column_str_short():
  s = _sc(["cat", "dog", "fish"]).__str__()
  assert s == _fixture("string_col_short.txt")


def test_string_column_str_truncated():
  s = _sc(["cat", "dog", "fish", "ant", "bee", "fox", "owl", "rat", "yak", "emu", "cow", "hen"]).__str__()
  assert s == _fixture("string_col_truncated.txt")


# --- Compilation (end-to-end through C++) ---

PREAMBLE = """\
import torch, torch.nn as nn
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Float, Integer, Boolean, String, Categorical, FederatedModel, Flow, Optimizer, load_params, dump_params

class S(NamedTuple):
  p: Optional[Dict[str, torch.Tensor]]
def init(d): return S(p=None)
def prepare(s: S): return s, s
def aggregate(ss: list[S]) -> S: return ss[0]
def finalize(a: S, i: S) -> S: return a
"""

MODEL = """
class M(FederatedModel):
  def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
  {source}
  def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d[list(d.keys())[0]].float().sum().unsqueeze(0) * self.w
  def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
  def load(self, s: S) -> None: load_params(self, s.p)
  def dump(self) -> S: return S(p=dump_params(self))

if __name__ == "__main__":
  import os
  from ifed_player import play
  play(os.path.dirname(__file__), datasets={data})
"""

TAIL = """
if __name__ == "__main__":
  import os
  from ifed_player import play
  play(os.path.dirname(__file__), datasets={data})
"""


def _compile_and_run(plan_fn, data: str):
  src = textwrap.dedent(inspect.getsource(plan_fn))
  body = textwrap.dedent("\n".join(src.splitlines()[1:]))
  lines = body.strip().splitlines()
  source = next(l.strip() for l in lines if l.strip().startswith("def source"))
  dataset = "\n".join(l for l in lines if not l.strip().startswith("def source"))

  code = PREAMBLE + dataset + MODEL.format(source=source, data=data)
  tmp_dir = tempfile.mkdtemp(prefix="ifed-test-plan-")
  path = os.path.join(tmp_dir, "plan.py")
  with open(path, "w") as f:
    f.write(code)
  try:
    r = subprocess.run(
      [sys.executable, path], capture_output=True, text=True,
      timeout=60, env={**os.environ},
    )
    assert r.returncode == 0, r.stderr
  finally:
    import shutil
    shutil.rmtree(tmp_dir, ignore_errors=True)


def test_compile_tensors():
  def plan():
    class D(Dataset):
      x = Float()
    def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
  _compile_and_run(plan, '[{"D": [{"x": 1.0}, {"x": 2.0}, {"x": 3.0}]}]')


def test_compile_field_access():
  def plan():
    class D(Dataset):
      a = Float()
      b = Integer()
    def source(self, d: D) -> Dict[str, torch.Tensor]: return {"a": d.a.tensor(), "b": d.b.tensor()}
  _compile_and_run(plan, '[{"D": [{"a": 1.0, "b": 1}, {"a": 2.0, "b": 2}]}]')


def test_compile_filter():
  def plan():
    class D(Dataset):
      x = Float()
      ok = Boolean()
    def source(self, d: D) -> Dict[str, torch.Tensor]: return d.filter(d.ok.tensor()).tensors()
  _compile_and_run(plan, '[{"D": [{"x": 1.0, "ok": True}, {"x": 2.0, "ok": False}, {"x": 3.0, "ok": True}]}]')


def test_compile_string_to_categorical():
  def plan():
    class D(Dataset):
      w = Float()
      s = String()
    def source(self, d: D) -> Dict[str, torch.Tensor]: return {"w": d.w.tensor(), "label": d.s.to_categorical(["a", "b"]).tensor()}
  _compile_and_run(plan, '[{"D": [{"w": 1.0, "s": "a"}, {"w": 2.0, "s": "b"}]}]')


def test_compile_string_eq():
  def plan():
    class D(Dataset):
      x = Float()
      c = String()
    def source(self, d: D) -> Dict[str, torch.Tensor]: return {"x": d.x.tensor(), "flag": d.c.eq("a")}
  _compile_and_run(plan, '[{"D": [{"x": 1.0, "c": "a"}, {"x": 2.0, "c": "b"}]}]')


def test_compile_categorical():
  def plan():
    class D(Dataset):
      x = Float()
      g = Categorical()
    def source(self, d: D) -> Dict[str, torch.Tensor]: return {"x": d.x.tensor(), "g": d.g.tensor()}
  _compile_and_run(plan, '[{"D": [{"x": 1.0, "g": 0}, {"x": 2.0, "g": 1}]}]')


def test_compile_batch_getters():
  def plan():
    class D(Dataset):
      x = Float()
      n = Integer()
      ok = Boolean()
    def source(self, d: D) -> Dict[str, torch.Tensor]: return {"f": d.floats().tensors(), "i": d.integers().tensors(), "b": d.booleans().tensors()}
  _compile_and_run(plan, '[{"D": [{"x": 1.0, "n": 5, "ok": True}, {"x": 2.0, "n": 10, "ok": False}]}]')


def _compile_and_run_full(plan_fn, data: str):
  src = textwrap.dedent(inspect.getsource(plan_fn))
  body = textwrap.dedent("\n".join(src.splitlines()[1:]))
  code = PREAMBLE + body + "\n" + TAIL.format(data=data)
  tmp_dir = tempfile.mkdtemp(prefix="ifed-test-plan-")
  path = os.path.join(tmp_dir, "plan.py")
  with open(path, "w") as f:
    f.write(code)
  try:
    r = subprocess.run(
      [sys.executable, path], capture_output=True, text=True,
      timeout=60, env={**os.environ},
    )
    assert r.returncode == 0, r.stderr
  finally:
    import shutil
    shutil.rmtree(tmp_dir, ignore_errors=True)


def test_compile_free_function():
  def plan():
    class D(Dataset):
      x = Float()
    def show_data(ds: D):
      ds.show()
    class M(FederatedModel):
      def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
      def source(self, d: D) -> Dict[str, torch.Tensor]:
        show_data(d)
        return d.tensors()
      def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
      def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
      def load(self, s: S) -> None: load_params(self, s.p)
      def dump(self) -> S: return S(p=dump_params(self))
  _compile_and_run_full(plan, '[{"D": [{"x": 1.0}, {"x": 2.0}, {"x": 3.0}]}]')


def test_compile_alias():
  def plan():
    class D(Dataset):
      x = Float()
    class M(FederatedModel):
      def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
      def source(self, d: D) -> Dict[str, torch.Tensor]:
        alias = d
        return alias.tensors()
      def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
      def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
      def load(self, s: S) -> None: load_params(self, s.p)
      def dump(self) -> S: return S(p=dump_params(self))
  _compile_and_run_full(plan, '[{"D": [{"x": 1.0}, {"x": 2.0}]}]')


def test_compile_free_function_transitive():
  def plan():
    class D(Dataset):
      x = Float()
    def inner(ds: D):
      ds.show()
    def outer(ds: D):
      inner(ds)
    class M(FederatedModel):
      def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
      def source(self, d: D) -> Dict[str, torch.Tensor]:
        outer(d)
        return d.tensors()
      def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
      def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
      def load(self, s: S) -> None: load_params(self, s.p)
      def dump(self) -> S: return S(p=dump_params(self))
  _compile_and_run_full(plan, '[{"D": [{"x": 1.0}, {"x": 2.0}, {"x": 3.0}]}]')


def _run_multifile(files: dict[str, str], main: str, data: str):
  tmp_dir = tempfile.mkdtemp(prefix="ifed-test-multi-")
  for name, content in files.items():
    with open(os.path.join(tmp_dir, name), "w") as f:
      f.write(textwrap.dedent(content))
  main_path = os.path.join(tmp_dir, main)
  with open(main_path, "a") as f:
    f.write(f"\nif __name__ == '__main__':\n  from ifed_player import play\n  play('{tmp_dir}', datasets={data})\n")
  try:
    r = subprocess.run(
      [sys.executable, main_path], capture_output=True, text=True,
      timeout=60, env={**os.environ},
    )
    assert r.returncode == 0, r.stderr
  finally:
    import shutil
    shutil.rmtree(tmp_dir, ignore_errors=True)


def test_server_constant_preserved():
  _run_multifile(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple, Optional
        from ifed import Dataset, Float, load_params, dump_params

        WEIGHTS = [0.5, 1.0, 1.5]

        class S(NamedTuple):
          p: Optional[Dict[str, torch.Tensor]]

        class D(Dataset):
          x = Float()
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params
        from data import D, S

        class M(FederatedModel):
          def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
          def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
          def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
          def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
          def load(self, s: S) -> None: load_params(self, s.p)
          def dump(self) -> S: return S(p=dump_params(self))
      """,
      "plan.py": """\
        import torch
        from data import S, D, WEIGHTS
        from agent import M

        def init(d): return S(p=None)
        def prepare(s: S): return s, s
        def aggregate(ss: list[S]) -> S:
          _ = WEIGHTS[0]
          return ss[0]
        def finalize(a: S, i: S) -> S: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}, {"x": 2.0}]}]',
  )


def test_server_named_tuple_with_nested_dict_type():
  _run_multifile(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple, Optional
        from ifed import Dataset, Float, load_params, dump_params

        class AgentState(NamedTuple):
          tensors: Optional[Dict[str, torch.Tensor]]
          counts: Dict[str, torch.Tensor]

        class D(Dataset):
          x = Float()
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params
        from data import D, AgentState

        class M(FederatedModel):
          def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
          def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
          def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
          def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
          def load(self, s: AgentState) -> None: load_params(self, s.tensors)
          def dump(self) -> AgentState: return AgentState(tensors=dump_params(self), counts={})
      """,
      "plan.py": """\
        import torch
        from data import AgentState, D
        from agent import M

        def init(d): return AgentState(tensors=None, counts={})
        def prepare(s: AgentState): return s, s
        def aggregate(ss: list[AgentState]) -> AgentState: return ss[0]
        def finalize(a: AgentState, i: AgentState) -> AgentState: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}, {"x": 2.0}]}]',
  )


def test_server_aggregate_in_separate_file():
  _run_multifile(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple, Optional
        from ifed import Dataset, Float, load_params, dump_params

        class S(NamedTuple):
          p: Optional[Dict[str, torch.Tensor]]

        class D(Dataset):
          x = Float()

        def aggregate(ss: list[S]) -> S: return ss[0]
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params
        from data import D, S

        class M(FederatedModel):
          def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
          def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
          def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
          def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
          def load(self, s: S) -> None: load_params(self, s.p)
          def dump(self) -> S: return S(p=dump_params(self))
      """,
      "plan.py": """\
        import torch
        from data import S, D, aggregate
        from agent import M

        def init(d): return S(p=None)
        def prepare(s: S): return s, s
        def finalize(a: S, i: S) -> S: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}, {"x": 2.0}]}]',
  )


def test_server_helper_class_used_by_phase():
  _run_multifile(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple, Optional
        from ifed import Dataset, Float, load_params, dump_params

        class S(NamedTuple):
          p: Optional[Dict[str, torch.Tensor]]

        class D(Dataset):
          x = Float()

        class Merger:
          def merge(self, ss: list) -> object:
            return ss[0]
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params
        from data import D, S

        class M(FederatedModel):
          def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
          def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
          def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
          def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
          def load(self, s: S) -> None: load_params(self, s.p)
          def dump(self) -> S: return S(p=dump_params(self))
      """,
      "plan.py": """\
        import torch
        from data import S, D, Merger
        from agent import M

        def init(d): return S(p=None)
        def prepare(s: S):
          _ = Merger()
          return s, s
        def aggregate(ss: list[S]) -> S: return ss[0]
        def finalize(a: S, i: S) -> S: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}, {"x": 2.0}]}]',
  )


def test_server_module_level_comprehension_used_by_aggregate():
  _run_multifile(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple, Optional
        from ifed import Dataset, Float, load_params, dump_params

        LOOKUP = {k: v for k, v in enumerate(range(10))}

        class S(NamedTuple):
          p: Optional[Dict[str, torch.Tensor]]

        class D(Dataset):
          x = Float()
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params
        from data import D, S

        class M(FederatedModel):
          def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
          def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
          def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
          def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
          def load(self, s: S) -> None: load_params(self, s.p)
          def dump(self) -> S: return S(p=dump_params(self))
      """,
      "plan.py": """\
        import torch
        from data import S, D, LOOKUP
        from agent import M

        def init(d): return S(p=None)
        def prepare(s: S): return s, s
        def aggregate(ss: list[S]) -> S:
          _ = LOOKUP[0]
          return ss[0]
        def finalize(a: S, i: S) -> S: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}, {"x": 2.0}]}]',
  )


def test_compile_name_collision():
  _run_multifile(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple, Optional
        from ifed import Dataset, Float, FederatedModel, Optimizer, load_params, dump_params

        class S(NamedTuple):
          p: Optional[Dict[str, torch.Tensor]]

        class D(Dataset):
          x = Float()

        def helper():
          return 42
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, Optimizer, load_params, dump_params
        from data import D, S

        class M(FederatedModel):
          def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
          def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
          def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0) * self.w
          def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
          def load(self, s: S) -> None: load_params(self, s.p)
          def dump(self) -> S: return S(p=dump_params(self))
      """,
      "plan.py": """\
        import torch
        from data import S, helper as helper2
        from agent import M

        def helper():
          return S(p=None)

        def init(d): return helper()
        def prepare(s: S):
          helper2()
          return s, s
        def aggregate(ss: list[S]) -> S: return ss[0]
        def finalize(a: S, i: S) -> S: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}, {"x": 2.0}]}]',
  )


def test_compile_collect_flow():
  _run_multifile(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple, Optional
        from ifed import Dataset, Float, load_params, dump_params

        class S(NamedTuple):
          p: Optional[Dict[str, torch.Tensor]]
          stats: Dict[str, torch.Tensor]

        class D(Dataset):
          x = Float()
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, load_params, dump_params
        from data import D, S

        class M(FederatedModel):
          def __init__(self):
            super().__init__(flow=Flow.Collect())
            self.w = nn.Parameter(torch.randn(1))
            self.count: int = 0
          def source(self, d: D) -> Dict[str, torch.Tensor]:
            self.count = d.len()
            return {"x": d.get_float("x").tensor()}
          def load(self, s: S) -> None: load_params(self, s.p)
          def dump(self) -> S:
            return S(p=dump_params(self), stats={"count": torch.tensor([self.count])})
      """,
      "plan.py": """\
        import torch
        from data import S, D
        from agent import M

        def init(d): return S(p=None, stats={})
        def prepare(s: S): return s, s
        def aggregate(ss: list[S]) -> S: return ss[0]
        def finalize(a: S, i: S) -> S: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}, {"x": 2.0}, {"x": 3.0}]}]',
  )


def _compile_error(files: dict[str, str], main: str, data: str) -> str:
  tmp_dir = tempfile.mkdtemp(prefix="ifed-test-err-")
  for name, content in files.items():
    with open(os.path.join(tmp_dir, name), "w") as f:
      f.write(textwrap.dedent(content))
  main_path = os.path.join(tmp_dir, main)
  with open(main_path, "a") as f:
    f.write(f"\nif __name__ == '__main__':\n  from ifed_player import play\n  play('{tmp_dir}', datasets={data})\n")
  try:
    r = subprocess.run(
      [sys.executable, main_path], capture_output=True, text=True,
      timeout=60, env={**os.environ},
    )
    assert r.returncode != 0, "Expected compilation to fail"
    return r.stderr
  finally:
    import shutil
    shutil.rmtree(tmp_dir, ignore_errors=True)


def test_collect_rejects_forward():
  stderr = _compile_error(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple
        from ifed import Dataset, Float, load_params, dump_params

        class S(NamedTuple):
          p: Dict[str, torch.Tensor]
        class D(Dataset):
          x = Float()
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, load_params, dump_params
        from data import D, S

        class M(FederatedModel):
          def __init__(self):
            super().__init__(flow=Flow.Collect())
            self.w = nn.Parameter(torch.randn(1))
          def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
          def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"].sum().unsqueeze(0)
          def load(self, s: S) -> None: load_params(self, s.p)
          def dump(self) -> S: return S(p=dump_params(self))
      """,
      "plan.py": """\
        from data import S, D
        from agent import M
        def init(m: M): return S(p=dict(m.state_dict()))
        def prepare(s: S): return s, s
        def aggregate(ss: list[S]) -> S: return ss[0]
        def finalize(a: S, i: S) -> S: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}]}]',
  )
  assert "forward" in stderr
  assert "Flow.Collect" in stderr


def test_collect_rejects_loss():
  stderr = _compile_error(
    files={
      "data.py": """\
        import torch
        from typing import Dict, NamedTuple
        from ifed import Dataset, Float, load_params, dump_params

        class S(NamedTuple):
          p: Dict[str, torch.Tensor]
        class D(Dataset):
          x = Float()
      """,
      "agent.py": """\
        import torch, torch.nn as nn
        from typing import Dict
        from ifed import FederatedModel, Flow, load_params, dump_params
        from data import D, S

        class M(FederatedModel):
          def __init__(self):
            super().__init__(flow=Flow.Collect())
            self.w = nn.Parameter(torch.randn(1))
          def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
          def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.sum()
          def load(self, s: S) -> None: load_params(self, s.p)
          def dump(self) -> S: return S(p=dump_params(self))
      """,
      "plan.py": """\
        from data import S, D
        from agent import M
        def init(m: M): return S(p=dict(m.state_dict()))
        def prepare(s: S): return s, s
        def aggregate(ss: list[S]) -> S: return ss[0]
        def finalize(a: S, i: S) -> S: return a
      """,
    },
    main="plan.py",
    data='[{"D": [{"x": 1.0}]}]',
  )
  assert "loss" in stderr
  assert "Flow.Collect" in stderr


def test_error_points_to_original_source():
  tmp_dir = tempfile.mkdtemp(prefix="ifed-test-errpath-")
  code = textwrap.dedent("""\
    import torch, torch.nn as nn
    from typing import Dict, NamedTuple
    from ifed import Dataset, Float, FederatedModel, Optimizer, load_params, dump_params

    class S(NamedTuple):
      p: Dict[str, torch.Tensor]
    class D(Dataset):
      x = Float()
    class M(FederatedModel):
      def __init__(self): super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd()), batch_size=2); self.w = nn.Parameter(torch.randn(1))
      def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
      def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor:
        bogus_undefined_var
        return d["x"].sum().unsqueeze(0) * self.w
      def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return o.square().sum()
      def load(self, s: S) -> None: load_params(self, s.p)
      def dump(self) -> S: return S(p=dump_params(self))
    def init(m): return S(p=dict(m.state_dict()))
    def prepare(s: S): return s, s
    def aggregate(ss: list[S]) -> S: return ss[0]
    def finalize(a: S, i: S) -> S: return a

    if __name__ == "__main__":
      import os
      from ifed_player import play
      play(os.path.dirname(__file__), datasets=[{"D": [{"x": 1.0}]}])
  """)
  plan_path = os.path.join(tmp_dir, "plan.py")
  with open(plan_path, "w") as f:
    f.write(code)
  try:
    r = subprocess.run(
      [sys.executable, plan_path], capture_output=True, text=True,
      timeout=60, env={**os.environ},
    )
    assert r.returncode != 0, "Expected compilation to fail"
    assert tmp_dir in r.stderr, f"Error should reference original dir {tmp_dir}, got:\n{r.stderr}"
    assert "work" not in r.stderr or tmp_dir in r.stderr
  finally:
    import shutil
    shutil.rmtree(tmp_dir, ignore_errors=True)


# --- track_* validation crosses the compile -> TorchScript -> C++ bridge boundary ---


# reproduces the motivating bug: a user track_sum() colliding with BinaryMetrics.update()'s own "tp" name.
def test_evaluate_reserved_name_collision_fails_at_runtime():
  tmp_dir = tempfile.mkdtemp(prefix="ifed-test-metric-reserved-")
  code = textwrap.dedent("""\
    import torch, torch.nn as nn
    from typing import Dict, NamedTuple, Optional
    from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, TrainEvaluate, EvalStage, EvalContext, BinaryMetrics, MetricsBundle, load_params, dump_params

    class S(NamedTuple):
      p: Optional[Dict[str, torch.Tensor]]
      metrics: MetricsBundle
    class D(Dataset):
      x = Float()
      label = Float()
    class M(FederatedModel):
      def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(), evaluate=TrainEvaluate(stage=EvalStage.BEFORE_TRAIN, dataset_frac=0.5)), batch_size=2)
        self.w = nn.Parameter(torch.zeros(1))
        self.metrics = BinaryMetrics()
      def source(self, d: D) -> Dict[str, torch.Tensor]: return d.tensors()
      def forward(self, d: Dict[str, torch.Tensor]) -> torch.Tensor: return d["x"] * self.w
      def loss(self, o: torch.Tensor, d: Dict[str, torch.Tensor]) -> torch.Tensor: return torch.nn.functional.binary_cross_entropy_with_logits(o, d["label"])
      def evaluate(self, o: torch.Tensor, d: Dict[str, torch.Tensor], ctx: EvalContext) -> None:
        self.metrics.update(o, d["label"], ctx)
        self.metrics.track_sum("tp", 5.0, ctx)
      def load(self, s: S) -> None: load_params(self, s.p)
      def dump(self) -> S: return S(p=dump_params(self), metrics=self.metrics.collect())
    def init(d): return S(p=None, metrics=MetricsBundle(scalars={}, histograms={}))
    def prepare(s: S): return s, s
    def aggregate(ss: list[S]) -> S: return ss[0]
    def finalize(a: S, i: S) -> S: return a

    if __name__ == "__main__":
      import os
      from ifed_player import play
      play(os.path.dirname(__file__), datasets=[{"D": [{"x": 1.0, "label": 0.0}, {"x": 2.0, "label": 1.0}, {"x": 3.0, "label": 0.0}, {"x": 4.0, "label": 1.0}]}])
  """)
  plan_path = os.path.join(tmp_dir, "plan.py")
  with open(plan_path, "w") as f:
    f.write(code)
  try:
    r = subprocess.run(
      [sys.executable, plan_path], capture_output=True, text=True,
      timeout=60, env={**os.environ},
    )
    assert r.returncode != 0, f"Expected agent training to fail, stdout:\n{r.stdout}"
    assert "Compilation successful!" in r.stdout, r.stdout
    assert "'tp'" in r.stderr, r.stderr
  finally:
    import shutil
    shutil.rmtree(tmp_dir, ignore_errors=True)
