import pytest
import torch.nn as nn

from ifed_compiler._frozen import (
  _dedup,
  _coalesce_prefixes,
  _detect_frozen_param_prefixes,
  _is_frozen,
)


# --- _dedup ---

def test_dedup_preserves_order():
  assert _dedup(["c", "a", "b"]) == ["c", "a", "b"]


def test_dedup_removes_duplicates_keeping_first_occurrence():
  assert _dedup(["a", "b", "a", "c", "b"]) == ["a", "b", "c"]


def test_dedup_empty_list():
  assert _dedup([]) == []


def test_dedup_single_element():
  assert _dedup(["x"]) == ["x"]


def test_dedup_all_same():
  assert _dedup(["x", "x", "x"]) == ["x"]


# --- _coalesce_prefixes ---

def test_coalesce_prefixes_empty_frozen_returns_empty():
  prefixes, exacts = _coalesce_prefixes([], ["a.b", "a.c"])
  assert prefixes == []
  assert exacts == []


def test_coalesce_prefixes_all_frozen_submodule_coalesced():
  all_names = ["frozen.weight", "frozen.bias"]
  frozen_names = ["frozen.weight", "frozen.bias"]
  prefixes, exacts = _coalesce_prefixes(frozen_names, all_names)
  assert prefixes == ["frozen."]
  assert exacts == []


def test_coalesce_prefixes_partial_freeze_not_coalesced():
  all_names = ["layer.weight", "layer.bias"]
  frozen_names = ["layer.weight"]
  prefixes, exacts = _coalesce_prefixes(frozen_names, all_names)
  assert prefixes == []
  assert exacts == ["layer.weight"]


def test_coalesce_prefixes_mixed_submodules():
  all_names = ["frozen.weight", "frozen.bias", "trainable.weight", "trainable.bias"]
  frozen_names = ["frozen.weight", "frozen.bias"]
  prefixes, exacts = _coalesce_prefixes(frozen_names, all_names)
  assert prefixes == ["frozen."]
  assert exacts == []


def test_coalesce_prefixes_top_level_exact_param():
  all_names = ["weight", "bias", "sub.weight"]
  frozen_names = ["weight"]
  prefixes, exacts = _coalesce_prefixes(frozen_names, all_names)
  assert prefixes == []
  assert exacts == ["weight"]


def test_coalesce_prefixes_raises_for_empty_frozen_name():
  with pytest.raises(ValueError, match="non-empty"):
    _coalesce_prefixes([""], ["a.b"])


def test_coalesce_prefixes_raises_for_blank_frozen_name():
  with pytest.raises(ValueError, match="non-empty"):
    _coalesce_prefixes(["   "], ["a.b"])


def test_coalesce_prefixes_raises_for_empty_all_name():
  with pytest.raises(ValueError, match="non-empty"):
    _coalesce_prefixes(["a.b"], [""])


def test_coalesce_prefixes_raises_for_blank_all_name():
  with pytest.raises(ValueError, match="non-empty"):
    _coalesce_prefixes(["a.b"], ["   "])


def test_coalesce_prefixes_multiple_fully_frozen_submodules():
  all_names = ["enc.weight", "enc.bias", "dec.weight", "dec.bias"]
  frozen_names = ["enc.weight", "enc.bias", "dec.weight", "dec.bias"]
  prefixes, exacts = _coalesce_prefixes(frozen_names, all_names)
  assert sorted(prefixes) == ["dec.", "enc."]
  assert exacts == []


def test_coalesce_prefixes_prefixes_sorted():
  all_names = ["z.weight", "z.bias", "a.weight", "a.bias"]
  frozen_names = ["z.weight", "z.bias", "a.weight", "a.bias"]
  prefixes, exacts = _coalesce_prefixes(frozen_names, all_names)
  assert prefixes == ["a.", "z."]


def test_coalesce_prefixes_deduplicates_exacts():
  all_names = ["w", "b"]
  frozen_names = ["w", "w"]
  prefixes, exacts = _coalesce_prefixes(frozen_names, all_names)
  assert exacts == ["w"]


# --- _detect_frozen_param_prefixes ---

class PartiallyFrozenModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.trainable = nn.Linear(4, 2)
    self.frozen = nn.Linear(4, 2)
    for p in self.frozen.parameters():
      p.requires_grad = False


class FullyFrozenModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.frozen1 = nn.Linear(4, 2)
    self.frozen2 = nn.Linear(4, 2)
    for p in self.parameters():
      p.requires_grad = False


class AllTrainableModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.layer = nn.Linear(4, 2)


def test_detect_frozen_param_prefixes_fully_frozen_submodule_coalesced():
  model = PartiallyFrozenModel()
  prefixes, exacts = _detect_frozen_param_prefixes(model)
  assert "frozen." in prefixes
  assert exacts == []


def test_detect_frozen_param_prefixes_trainable_submodule_not_in_prefixes():
  model = PartiallyFrozenModel()
  prefixes, exacts = _detect_frozen_param_prefixes(model)
  assert "trainable." not in prefixes


def test_detect_frozen_param_prefixes_no_frozen_params():
  model = AllTrainableModel()
  prefixes, exacts = _detect_frozen_param_prefixes(model)
  assert prefixes == []
  assert exacts == []


def test_detect_frozen_param_prefixes_all_frozen():
  model = FullyFrozenModel()
  prefixes, exacts = _detect_frozen_param_prefixes(model)
  assert sorted(prefixes) == ["frozen1.", "frozen2."]
  assert exacts == []


# --- _is_frozen ---

def test_is_frozen_matches_prefix():
  assert _is_frozen("frozen.weight", prefixes=["frozen."], exacts=[]) is True


def test_is_frozen_matches_prefix_for_nested_param():
  assert _is_frozen("frozen.sub.weight", prefixes=["frozen."], exacts=[]) is True


def test_is_frozen_does_not_match_non_prefixed_param():
  assert _is_frozen("trainable.weight", prefixes=["frozen."], exacts=[]) is False


def test_is_frozen_matches_exact():
  assert _is_frozen("bias", prefixes=[], exacts=["bias"]) is True


def test_is_frozen_exact_does_not_match_similar_name():
  assert _is_frozen("biases", prefixes=[], exacts=["bias"]) is False


def test_is_frozen_no_prefixes_no_exacts():
  assert _is_frozen("any.param", prefixes=[], exacts=[]) is False


def test_is_frozen_skips_empty_prefix():
  assert _is_frozen("weight", prefixes=[""], exacts=[]) is False


def test_is_frozen_skips_empty_exact():
  assert _is_frozen("", prefixes=[], exacts=[""]) is False


def test_is_frozen_matches_exact_over_prefix_irrelevance():
  assert _is_frozen("weight", prefixes=["frozen."], exacts=["weight"]) is True


def test_is_frozen_prefix_partial_word_does_not_match_different_submodule():
  assert _is_frozen("freezer.weight", prefixes=["frozen."], exacts=[]) is False
