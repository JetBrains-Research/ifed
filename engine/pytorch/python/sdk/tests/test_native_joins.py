import random

import pytest
import torch

from helpers import string_column

Dataset = torch.classes.ifed.Dataset
MODES = ["inner", "left", "right", "outer"]


def make_dataset(keys, side, key_name, strings=False):
  n = len(keys)
  values = {
    key_name: keys,
    "value": [100 * side + i if i % 3 else None for i in range(n)],
    "text": [f"{side}-{i}" if i % 2 else None for i in range(n)],
    "group": [side] * n,
  }
  tensors = {
    "value": torch.tensor([v or 0 for v in values["value"]], dtype=torch.int64),
    "group": torch.full((n,), side, dtype=torch.int64),
    "matrix": torch.arange(n * 4, dtype=torch.float32).reshape(n, 2, 2),
    "empty": torch.empty(n, 0, 3),
  }
  text = {"text": string_column([v or "" for v in values["text"]])}
  if strings:
    text[key_name] = string_column([v or "" for v in keys])
  else:
    tensors[key_name] = torch.tensor([v or 0 for v in keys], dtype=torch.int64)
  masks = {name: torch.tensor([v is None for v in column], dtype=torch.bool)
           for name, column in values.items()}
  values["matrix"] = tensors["matrix"].tolist()
  values["empty"] = tensors["empty"].tolist()
  return Dataset.create(tensors, text, masks, ["group"]), values


def reference(left, right, left_key, right_key, how):
  pairs = []
  matched = set()
  for i, key in enumerate(left[left_key]):
    matches = [j for j, other in enumerate(right[right_key]) if key is not None and other == key]
    assert len(matches) <= 1
    if matches:
      pairs.append((i, matches[0]))
      matched.add(matches[0])
    elif how in ("left", "outer"):
      pairs.append((i, None))
  if how in ("right", "outer"):
    pairs.extend((None, j) for j in range(len(right[right_key])) if j not in matched)
  output = {}
  for name, values in left.items():
    output[name] = [values[i] if i is not None else
                    right[right_key][j] if name == left_key == right_key else None for i, j in pairs]
  for name, values in right.items():
    if name == left_key == right_key:
      continue
    out_name = name + "_right" if name in left else name
    output[out_name] = [values[j] if j is not None else None for i, j in pairs]
  return output


def snapshot(ds):
  result = {}
  for name, tensor in ds.tensors().items():
    mask = ds.get_integer(name).is_null()
    if mask.dim() > 1:
      mask = mask.flatten(1).any(1)
    result[name] = [None if null else value for value, null in zip(tensor.tolist(), mask.tolist())]
  for name in ds.strings().names():
    column = ds.get_string(name)
    values = [column.get(i) for i in range(ds.len())]
    unique = list(dict.fromkeys(values))
    probe = Dataset.create({"probe": torch.ones(len(unique), dtype=torch.int64)},
                           {name: string_column(unique)}, {}, [])
    nulls = ds.join(probe, name, "left").get_integer("probe").is_null().tolist()
    result[name] = [None if null else value for value, null in zip(values, nulls)]
  return result


@pytest.mark.parametrize("how", MODES)
@pytest.mark.parametrize("strings", [False, True])
@pytest.mark.parametrize("different_names", [False, True])
def test_complete_join_matches_reference(how, strings, different_names):
  keys = [None, 0, 2, 2, 7]
  other = [2, None, 0, 3, None]
  if strings:
    text = {None: None, 0: "", 2: "a\x00b", 3: "é", 7: "界"}
    keys, other = [text[k] for k in keys], [text[k] for k in other]
  right_key = "right_id" if different_names else "id"
  left, left_rows = make_dataset(keys, 1, "id", strings)
  right, right_rows = make_dataset(other, 2, right_key, strings)
  joined = left.join_on(right, "id", right_key, how)
  assert snapshot(joined) == reference(left_rows, right_rows, "id", right_key, how)
  assert list(joined.tensors()["matrix"].shape) == [joined.len(), 2, 2]
  assert list(joined.tensors()["matrix_right"].shape) == [joined.len(), 2, 2]
  assert list(joined.tensors()["empty"].shape) == [joined.len(), 0, 3]
  assert sorted(joined.categoricals().names()) == ["group", "group_right"]


@pytest.mark.parametrize("how", MODES)
@pytest.mark.parametrize("strings", [False, True])
@pytest.mark.parametrize("left_empty,right_empty", [(True, False), (False, True), (True, True)])
def test_empty_sides(how, strings, left_empty, right_empty):
  key = "a" if strings else 1
  left, left_rows = make_dataset([] if left_empty else [key], 1, "id", strings)
  right, right_rows = make_dataset([] if right_empty else [key], 2, "id", strings)
  joined = left.join(right, "id", how)
  assert snapshot(joined) == reference(left_rows, right_rows, "id", "id", how)
  assert list(joined.tensors()["matrix"].shape) == [joined.len(), 2, 2]


@pytest.mark.parametrize("how", MODES)
@pytest.mark.parametrize("strings", [False, True])
def test_duplicate_right_keys_fail_privately_even_when_unmatched(how, strings):
  private = "PRIVATE_JOIN_SENTINEL"
  key, unmatched = (private, "unmatched") if strings else (123456789, -1)
  left, _ = make_dataset([unmatched], 1, private, strings)
  right, _ = make_dataset([key, key], 2, private, strings)
  with pytest.raises(RuntimeError) as error:
    left.join(right, private, how)
  assert "DATASET_JOIN_DUPLICATE_KEY" in str(error.value)
  assert private not in str(error.value)
  assert "123456789" not in str(error.value)
  valid, _ = make_dataset([unmatched], 2, private, strings)
  assert left.join(valid, private, "inner").len() == 1


@pytest.mark.parametrize("strings", [False, True])
def test_randomized_join_parity(strings):
  rng = random.Random(401)
  domain = ["", "a", "a\x00b", "é", "界"] if strings else [-2, -1, 0, 1, 2]
  for _ in range(30):
    keys = rng.choices([None] + domain, k=rng.randrange(10))
    other = rng.sample(domain, k=rng.randrange(6)) + [None] * rng.randrange(3)
    rng.shuffle(other)
    left, left_rows = make_dataset(keys, 1, "id", strings)
    right, right_rows = make_dataset(other, 2, "id", strings)
    for how in MODES:
      assert snapshot(left.join(right, "id", how)) == reference(left_rows, right_rows, "id", "id", how)


@pytest.mark.parametrize("cross_type", [False, True])
@pytest.mark.parametrize("collision_side", ["left", "right"])
def test_unresolved_suffix_collisions_fail(cross_type, collision_side):
  left = {"id": torch.tensor([1]), "value": torch.tensor([2])}
  right = {"id": torch.tensor([1]), "value": torch.tensor([3])}
  left_text, right_text = {}, {}
  target = (left_text if cross_type else left) if collision_side == "left" else (right_text if cross_type else right)
  target["value_right"] = string_column(["secret"]) if cross_type else torch.tensor([4])
  with pytest.raises(RuntimeError, match="DATASET_JOIN_COLUMN_COLLISION"):
    Dataset.create(left, left_text, {}, []).join(Dataset.create(right, right_text, {}, []), "id", "inner")


def test_different_key_names_are_retained_and_suffixed_if_needed():
  left = Dataset.create({"id": torch.tensor([1]), "uid": torch.tensor([99])}, {}, {}, [])
  right = Dataset.create({"uid": torch.tensor([2])}, {}, {}, [])
  assert snapshot(left.join_on(right, "id", "uid", "outer")) == {
    "id": [1, None], "uid": [99, None], "uid_right": [None, 2],
  }


def test_incompatible_key_types_fail():
  integers = Dataset.create({"id": torch.tensor([1])}, {}, {}, [])
  strings = Dataset.create({}, {"id": string_column(["1"])}, {}, [])
  categories = Dataset.create({"id": torch.tensor([1])}, {}, {}, ["id"])
  for right in (strings, categories):
    with pytest.raises(RuntimeError, match="DATASET_JOIN_KEY_INVALID"):
      integers.join(right, "id", "outer")


def test_coalesced_categorical_key_keeps_metadata():
  left = Dataset.create({"id": torch.tensor([1])}, {}, {}, ["id"])
  right = Dataset.create({"id": torch.tensor([2])}, {}, {}, ["id"])
  joined = left.join(right, "id", "outer")
  assert joined.categoricals().names() == ["id"]
  assert joined.get_categorical("id").tensor().tolist() == [1, 2]
  assert joined.get_categorical("id").is_null().tolist() == [False, False]


def scripted_join(left: torch.classes.ifed.Dataset, right: torch.classes.ifed.Dataset, how: str):
  return left.join_on(right, "id", "right_id", how)


@pytest.mark.parametrize("how", MODES)
def test_join_survives_torchscript_serialization(tmp_path, how):
  path = tmp_path / "join.pt"
  torch.jit.save(torch.jit.script(scripted_join), str(path))
  loaded = torch.jit.load(path)
  left, left_rows = make_dataset([1, 1, None], 1, "id")
  right, right_rows = make_dataset([1, 2, None], 2, "right_id")
  assert snapshot(loaded(left, right, how)) == reference(left_rows, right_rows, "id", "right_id", how)


def test_scripted_duplicate_error_preserves_process():
  compiled = torch.jit.script(scripted_join)
  left, _ = make_dataset([1], 1, "id")
  right, _ = make_dataset([1, 1], 2, "right_id")
  with pytest.raises((RuntimeError, torch.jit.Error), match="DATASET_JOIN_DUPLICATE_KEY"):
    compiled(left, right, "inner")
  valid, _ = make_dataset([1], 2, "right_id")
  assert compiled(left, valid, "inner").len() == 1
