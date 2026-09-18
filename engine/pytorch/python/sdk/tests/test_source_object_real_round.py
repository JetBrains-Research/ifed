"""source= an object, run for real: the wire invariant, a tokenizer, and multi-dataset joins."""

import os
import shutil
from pathlib import Path
from typing import Dict, List

import pytest
import torch
import torch.nn as nn

import ifed
from ifed import Dataset, Float, Integer, Loss, String


def _repo_root() -> Path:
  for parent in Path(__file__).resolve().parents:
    if (parent / ".git").exists():
      return parent
  raise RuntimeError("could not locate repo root above " + __file__)


def _run(plan, iterations, store):
  with ifed.submit(plan, store, iterations=iterations) as task:
    task.wait()
    return task.result()


# --- the wire invariant: a frozen param + a buffer on source= must never reach the wire ---

class Xs(Dataset):
  a = Float()
  b = Float()
  species = Integer()


class WireNet(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(3)
    self.fc = nn.Linear(2, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(x)


class FrozenAndBufferedSource(ifed.Source):
  """A frozen Linear and a buffer, held but never read in forward -- CPU-only per #321."""

  def __init__(self):
    super().__init__()
    self.frozen = nn.Linear(1, 2)
    for p in self.frozen.parameters():
      p.requires_grad_(False)
    self.register_buffer("scale", torch.tensor([3.0]))

  def forward(self, data: Xs) -> Dict[str, torch.Tensor]:
    return {"x": torch.stack([data.a.tensor(), data.b.tensor()], dim=1),
            "species": data.species.tensor()}


XS_ROWS = [{"a": 0.1 * i, "b": 0.2 * i, "species": i % 3} for i in range(30)]
WIRE_STORE = ifed.LocalDatastore(datasets=[
  ifed.BuiltInDataset("Xs", XS_ROWS), ifed.BuiltInDataset("Xs", XS_ROWS),
])


def test_a_real_round_dumps_exactly_nets_trainable_params_and_nothing_from_the_source():
  plan = ifed.build_train(
    net=WireNet(), source=FrozenAndBufferedSource(), target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=1, store=WIRE_STORE)
  assert set(state.params) == {"fc.weight", "fc.bias"}
  for leaked in ("frozen.weight", "frozen.bias", "scale", "src.frozen.weight", "src.scale"):
    assert leaked not in state.params


def test_a_frozen_and_buffered_source_keeps_training_across_several_real_rounds():
  # the failure mode the invariant predicts if it breaks: load_params rejecting a stray key
  plan = ifed.build_train(
    net=WireNet(), source=FrozenAndBufferedSource(), target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=3, store=WIRE_STORE)
  assert state.round == 3
  assert set(state.params) == {"fc.weight", "fc.bias"}
  assert state.metrics.scalars["n"] == pytest.approx(60.0)


class FlipSource(ifed.Source):
  """Frozen at build time, so it passes the refusal; flips itself trainable inside forward."""

  def __init__(self):
    super().__init__()
    self.leak = nn.Parameter(torch.zeros(6), requires_grad=False)

  def forward(self, data: Xs) -> Dict[str, torch.Tensor]:
    self.leak.requires_grad_(True)
    self.leak.copy_(data.a.tensor()[:6])
    return {"x": torch.stack([data.a.tensor(), data.b.tensor()], dim=1),
            "species": data.species.tensor()}


def test_a_source_that_flips_a_frozen_parameter_trainable_at_runtime_never_reaches_the_wire():
  plan = ifed.build_train(
    net=WireNet(), source=FlipSource(), target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=1, store=WIRE_STORE)
  assert set(state.params) == {"fc.weight", "fc.bias"}
  assert "leak" not in state.params


class ScriptedFlip(nn.Module):
  """Flips its own frozen parameter trainable inside a scripted forward."""

  def __init__(self):
    super().__init__()
    self.leak = nn.Parameter(torch.zeros(3), requires_grad=False)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    self.leak.requires_grad_(True)
    return x


def test_a_scripted_forward_really_does_flip_a_frozen_parameter_trainable():
  scripted = torch.jit.script(ScriptedFlip())
  assert not scripted.leak.requires_grad
  scripted(torch.zeros(1))
  # without this the two wire gates above would pass on a no-op flip
  assert scripted.leak.requires_grad


class TopLevelParamNet(nn.Module):
  """A trainable parameter at the top level: dump key 'net.w' cuts down to wire key 'w'."""

  def __init__(self):
    super().__init__()
    torch.manual_seed(3)
    self.w = nn.Parameter(torch.randn(2, 3) * 0.1)
    self.b = nn.Parameter(torch.zeros(3))

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return x @ self.w + self.b


class CollidingSource(ifed.Source):
  """Same leaf name as the net's own parameter: dump key 'src.w' cuts down to 'w' too."""

  def __init__(self):
    super().__init__()
    self.w = nn.Parameter(torch.full((2, 3), -999.0), requires_grad=False)

  def forward(self, data: Xs) -> Dict[str, torch.Tensor]:
    self.w.requires_grad_(True)
    return {"x": torch.stack([data.a.tensor(), data.b.tensor()], dim=1),
            "species": data.species.tensor()}


def test_a_sources_parameter_with_the_nets_own_leaf_name_does_not_overwrite_it_on_the_wire():
  plan = ifed.build_train(
    net=TopLevelParamNet(), source=CollidingSource(), target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=3, store=WIRE_STORE)
  assert set(state.params) == {"w", "b"}
  assert not torch.allclose(state.params["w"], torch.full((2, 3), -999.0))


class NonTensorStateSource(ifed.Source):
  """Non-tensor source state -- a lookup dict, a name list, a plain int -- baked, not wired."""

  def __init__(self):
    super().__init__()
    self.synonyms: Dict[str, List[str]] = {
      "0": ["setosa"], "1": ["versicolor"], "2": ["virginica"],
    }
    self.order: List[str] = ["a", "b"]
    self.scale: int = 2

  def forward(self, data: Xs) -> Dict[str, torch.Tensor]:
    out = data.tensors()
    # every one of the three is read, so none can be an attribute TorchScript quietly dropped
    width = float(len(self.synonyms["1"][0]))
    out[self.order[0]] = out[self.order[0]] * float(self.scale) + width
    out["x"] = torch.stack([out["a"], out["b"]], dim=1)
    return out


def test_a_source_holding_a_dict_a_list_and_an_int_trains_through_a_real_round():
  plan = ifed.build_train(
    net=WireNet(), source=NonTensorStateSource(), target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=1, store=WIRE_STORE)
  assert set(state.params) == {"fc.weight", "fc.bias"}
  assert state.metrics.scalars["n"] == pytest.approx(60.0)


# --- a tokenizer travels inside model.pt through a real round, with no side-car file ---

TOK_JSON = str(_repo_root() / "examples" / "pytorch-text-classification" / "tokenizer.json")


class Reviews(Dataset):
  text = String()
  label = Integer()


class TextNet(nn.Module):
  def __init__(self, vocab: int, pad: int):
    super().__init__()
    torch.manual_seed(1)
    self.emb = nn.Embedding(vocab, 8, padding_idx=pad)
    self.fc = nn.Linear(8, 2)

  def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
    mask = attention_mask.unsqueeze(-1).float()
    pooled = (self.emb(input_ids) * mask).sum(dim=1) / mask.sum(dim=1).clamp_min(1.0)
    return self.fc(pooled)


class TextSource(ifed.Source):
  def __init__(self, path: str, max_len: int):
    super().__init__()
    self.tok = ifed.Tokenizer.from_file(path, max_len)

  def forward(self, data: Reviews) -> Dict[str, torch.Tensor]:
    input_ids, attention_mask = data.text.tokenize(self.tok)
    return {
      "input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor(),
    }


_REVIEW_SAMPLES = [
  ("a great movie", 1), ("an awful film", 0), ("wonderful acting", 1), ("boring plot", 0),
] * 8
REVIEW_ROWS = [{"text": text, "label": label} for text, label in _REVIEW_SAMPLES]
TEXT_STORE = ifed.LocalDatastore(datasets=[
  ifed.BuiltInDataset("Reviews", REVIEW_ROWS), ifed.BuiltInDataset("Reviews", REVIEW_ROWS),
])


def test_a_tokenizer_held_by_the_source_leaves_no_json_side_car_after_a_real_round():
  src = TextSource(TOK_JSON, 16)
  plan = ifed.build_train(
    net=TextNet(src.tok.vocab_size(), src.tok.pad_id()), source=src, target="label",
    loss=Loss.cross_entropy, batch_size=8,
  )
  task = ifed.submit(plan, TEXT_STORE, iterations=1, keep=True)
  try:
    state = task.wait().result()
    assert state.metrics.scalars["n"] == pytest.approx(64.0)
    all_files = [name for _, _, files in os.walk(task.work_dir) for name in files]
    assert all_files, "work_dir walk found no files at all -- the check below would be vacuous"
    found = [name for name in all_files if "tokenizer" in name.lower()]
    assert found == []
  finally:
    shutil.rmtree(task.work_dir, ignore_errors=True)


# --- a multi-dataset source object joins two, then three, datasets through a real round ---

class Iris2(Dataset):
  sepal_length = Float()
  species = Integer()


class Counts(Dataset):
  count = Integer()


class Bumps(Dataset):
  bump = Integer()


class JoinNet(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(7)
    self.fc = nn.Linear(2, 3)

  def forward(self, sepal_length: torch.Tensor, count: torch.Tensor) -> torch.Tensor:
    return self.fc(torch.stack([sepal_length, count], dim=1))


class TwoDatasetSource(ifed.Source):
  def forward(self, iris: Iris2, counts: Counts) -> Dict[str, torch.Tensor]:
    return {
      "sepal_length": iris.sepal_length.tensor(), "count": counts.count.tensor().float(),
      "species": iris.species.tensor(),
    }


class ThreeDatasetSource(ifed.Source):
  def forward(self, iris: Iris2, counts: Counts, bumps: Bumps) -> Dict[str, torch.Tensor]:
    return {
      "sepal_length": iris.sepal_length.tensor() + bumps.bump.tensor().float(),
      "count": counts.count.tensor().float(), "species": iris.species.tensor(),
      # unused by JoinNet and not the target -- proves an extra key never breaks the round
      "bump": bumps.bump.tensor().float(),
    }


IRIS2_ROWS = [{"sepal_length": 5.0 + (i % 3) * 0.4, "species": i % 3} for i in range(24)]
COUNTS_ROWS = [{"count": (i % 4) + 1} for i in range(24)]
BUMPS_ROWS = [{"bump": i % 2} for i in range(24)]

JOIN2_STORE = ifed.LocalDatastore(datasets=[
  ifed.BuiltInDataset("Iris2", IRIS2_ROWS), ifed.BuiltInDataset("Counts", COUNTS_ROWS),
  ifed.BuiltInDataset("Iris2", IRIS2_ROWS), ifed.BuiltInDataset("Counts", COUNTS_ROWS),
])
JOIN3_STORE = ifed.LocalDatastore(datasets=[
  ifed.BuiltInDataset("Iris2", IRIS2_ROWS), ifed.BuiltInDataset("Counts", COUNTS_ROWS),
  ifed.BuiltInDataset("Bumps", BUMPS_ROWS),
  ifed.BuiltInDataset("Iris2", IRIS2_ROWS), ifed.BuiltInDataset("Counts", COUNTS_ROWS),
  ifed.BuiltInDataset("Bumps", BUMPS_ROWS),
])


def test_a_two_dataset_source_object_trains_through_a_real_round():
  plan = ifed.build_train(
    net=JoinNet(), source=TwoDatasetSource(), target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=2, store=JOIN2_STORE)
  assert state.round == 2
  assert set(state.params) == {"fc.weight", "fc.bias"}
  assert state.metrics.scalars["n"] == pytest.approx(48.0)


def test_a_three_dataset_source_object_trains_through_a_real_round():
  plan = ifed.build_train(
    net=JoinNet(), source=ThreeDatasetSource(), target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=2, store=JOIN3_STORE)
  assert state.round == 2
  assert set(state.params) == {"fc.weight", "fc.bias"}
  assert state.metrics.scalars["n"] == pytest.approx(48.0)


# --- no cap either side: five datasets in, ten columns bound by name out ---

class Wide0(Dataset):
  c0 = Float()
  c1 = Float()
  species = Integer()


class Wide1(Dataset):
  c2 = Float()
  c3 = Float()


class Wide2(Dataset):
  c4 = Float()
  c5 = Float()


class Wide3(Dataset):
  c6 = Float()
  c7 = Float()


class Wide4(Dataset):
  c8 = Float()
  c9 = Float()


class TenColumnNet(nn.Module):
  def __init__(self):
    super().__init__()
    torch.manual_seed(11)
    self.fc = nn.Linear(10, 3)

  def forward(
    self, c0: torch.Tensor, c1: torch.Tensor, c2: torch.Tensor, c3: torch.Tensor,
    c4: torch.Tensor, c5: torch.Tensor, c6: torch.Tensor, c7: torch.Tensor,
    c8: torch.Tensor, c9: torch.Tensor,
  ) -> torch.Tensor:
    return self.fc(torch.stack([c0, c1, c2, c3, c4, c5, c6, c7, c8, c9], dim=1))


class FiveDatasetSource(ifed.Source):
  def forward(
    self, w0: Wide0, w1: Wide1, w2: Wide2, w3: Wide3, w4: Wide4,
  ) -> Dict[str, torch.Tensor]:
    return {
      "c0": w0.c0.tensor(), "c1": w0.c1.tensor(),
      "c2": w1.c2.tensor(), "c3": w1.c3.tensor(),
      "c4": w2.c4.tensor(), "c5": w2.c5.tensor(),
      "c6": w3.c6.tensor(), "c7": w3.c7.tensor(),
      "c8": w4.c8.tensor(), "c9": w4.c9.tensor(),
      "species": w0.species.tensor(),
    }


def _wide_rows(first: int) -> List[Dict[str, float]]:
  return [
    {f"c{first}": 0.5 + (i % 3) * 0.3, f"c{first + 1}": 1.0 - (i % 4) * 0.2} for i in range(24)
  ]


WIDE0_ROWS = [dict(row, species=i % 3) for i, row in enumerate(_wide_rows(0))]

WIDE_STORE = ifed.LocalDatastore(datasets=[
  dataset
  for _ in range(2)
  for dataset in (
    ifed.BuiltInDataset("Wide0", WIDE0_ROWS),
    ifed.BuiltInDataset("Wide1", _wide_rows(2)),
    ifed.BuiltInDataset("Wide2", _wide_rows(4)),
    ifed.BuiltInDataset("Wide3", _wide_rows(6)),
    ifed.BuiltInDataset("Wide4", _wide_rows(8)),
  )
])


def test_a_five_dataset_source_and_a_ten_column_net_train_through_a_real_round():
  plan = ifed.build_train(
    net=TenColumnNet(), source=FiveDatasetSource(), target="species", loss=Loss.cross_entropy,
  )
  state = _run(plan, iterations=2, store=WIDE_STORE)
  assert state.round == 2
  assert set(state.params) == {"fc.weight", "fc.bias"}
  assert state.metrics.scalars["n"] == pytest.approx(48.0)
