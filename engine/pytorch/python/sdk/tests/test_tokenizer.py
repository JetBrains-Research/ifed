import os
import subprocess
import sys
import tempfile

import pytest
import torch

from ifed_agent_abi import get_library
get_library()

Tokenizer = torch.classes.ifed.Tokenizer
StringColumn = torch.classes.ifed.StringColumn

# tests/ → sdk/ → python/ → pytorch/ → engine/ → repo root
_TOK_JSON = os.path.normpath(os.path.join(
  os.path.dirname(os.path.abspath(__file__)),
  "../../../../../examples/pytorch-text-classification/tokenizer.json",
))


def _tok(max_len: int = 16) -> "torch.classes.ifed.Tokenizer":
  with open(_TOK_JSON, "r", encoding="utf-8") as f:
    blob = f.read()
  return Tokenizer(blob, max_len)


def _sc(values: list) -> "torch.classes.ifed.StringColumn":
  encoded = [v.encode("utf-8") for v in values]
  offsets = [0]
  for b in encoded:
    offsets.append(offsets[-1] + len(b))
  flat = b"".join(encoded)
  return StringColumn.from_raw(
    torch.tensor(offsets, dtype=torch.int64),
    torch.frombuffer(bytearray(flat), dtype=torch.uint8).clone() if flat else torch.empty(0, dtype=torch.uint8),
  )


# --- Tokenizer custom-class construction and accessors ---

def test_tokenizer_vocab_size_positive():
  tok = _tok()
  assert tok.vocab_size() > 0


def test_tokenizer_pad_id():
  tok = _tok()
  assert tok.pad_id() == 0


def test_tokenizer_unk_id():
  # [UNK] is id 1 in the example tokenizer.json
  tok = _tok()
  assert tok.token_to_id("[UNK]") == 1


def test_tokenizer_cls_id():
  # [CLS] is id 2 in the example tokenizer.json
  tok = _tok()
  assert tok.token_to_id("[CLS]") == 2


def test_tokenizer_sep_id():
  # [SEP] is id 3 in the example tokenizer.json
  tok = _tok()
  assert tok.token_to_id("[SEP]") == 3


def test_tokenizer_token_to_id_known_token():
  tok = _tok()
  # "[PAD]" is id 0 in the example tokenizer.json
  assert tok.token_to_id("[PAD]") == 0


def test_tokenizer_token_to_id_absent_token_returns_minus_one():
  tok = _tok()
  assert tok.token_to_id("__definitely_not_in_vocab__") == -1


def test_tokenizer_construct_fails_on_invalid_json():
  with pytest.raises(RuntimeError):
    Tokenizer("not valid json at all", 16)


def test_tokenizer_construct_fails_on_zero_max_len():
  with open(_TOK_JSON, "r", encoding="utf-8") as f:
    blob = f.read()
  with pytest.raises(RuntimeError):
    Tokenizer(blob, 0)


def test_tokenizer_construct_fails_on_negative_max_len():
  with open(_TOK_JSON, "r", encoding="utf-8") as f:
    blob = f.read()
  with pytest.raises(RuntimeError):
    Tokenizer(blob, -1)


# --- StringColumn.tokenize() output shape ---

def test_tokenize_ids_shape():
  tok = _tok(max_len=16)
  ids, mask = _sc(["great movie", "terrible film"]).tokenize(tok, True)
  assert ids.shape == (2, 16)


def test_tokenize_mask_shape():
  tok = _tok(max_len=16)
  ids, mask = _sc(["great movie", "terrible film"]).tokenize(tok, True)
  assert mask.shape == (2, 16)


def test_tokenize_ids_dtype_int64():
  tok = _tok(max_len=16)
  ids, _ = _sc(["great"]).tokenize(tok, True)
  assert ids.dtype == torch.int64


def test_tokenize_mask_dtype_int64():
  tok = _tok(max_len=16)
  _, mask = _sc(["great"]).tokenize(tok, True)
  assert mask.dtype == torch.int64


# --- StringColumn.tokenize() mask values ---

def test_tokenize_mask_real_tokens_are_one():
  tok = _tok(max_len=16)
  # "great" tokenizes to CLS + great + SEP = 3 tokens with add_special_tokens
  ids, mask = _sc(["great"]).tokenize(tok, True)
  # at least the first positions must be 1
  assert mask[0, 0].item() == 1


def test_tokenize_mask_padding_positions_are_zero():
  # very short text in a large window — padding slots must be 0
  tok = _tok(max_len=16)
  ids, mask = _sc(["great"]).tokenize(tok, True)
  # token count for "great" is 3 (CLS+great+SEP); positions 3..15 must be 0
  assert mask[0, 3:].sum().item() == 0


def test_tokenize_padding_slots_use_pad_id():
  tok = _tok(max_len=16)
  ids, mask = _sc(["great"]).tokenize(tok, True)
  pad = tok.pad_id()
  # all zero-mask positions must hold pad_id
  zero_positions = (mask[0] == 0)
  assert (ids[0][zero_positions] == pad).all().item()


# --- StringColumn.tokenize() add_special_tokens flag ---

def test_tokenize_add_special_tokens_true_adds_cls_sep():
  tok = _tok(max_len=16)
  ids, mask = _sc(["great"]).tokenize(tok, True)
  # first real token must be CLS, last real token must be SEP
  n_real = mask[0].sum().item()
  assert ids[0, 0].item() == tok.token_to_id("[CLS]")
  assert ids[0, n_real - 1].item() == tok.token_to_id("[SEP]")


def test_tokenize_add_special_tokens_false_no_cls_sep():
  tok = _tok(max_len=16)
  ids_no, mask_no = _sc(["great"]).tokenize(tok, False)
  ids_yes, mask_yes = _sc(["great"]).tokenize(tok, True)
  # without special tokens fewer real tokens are produced
  assert mask_no[0].sum().item() < mask_yes[0].sum().item()
  # first token must not be CLS
  assert ids_no[0, 0].item() != tok.token_to_id("[CLS]")


# --- StringColumn.tokenize() right-truncation ---

def test_tokenize_truncates_to_max_len():
  # very small max_len forces truncation even for a short phrase
  tok = _tok(max_len=4)
  long_text = "great movie was absolute masterpiece and it was wonderful"
  ids, mask = _sc([long_text]).tokenize(tok, True)
  assert ids.shape == (1, 4)
  # all 4 positions should be filled (mask all 1)
  assert mask[0].sum().item() == 4


def test_tokenize_truncated_ids_no_overflow():
  tok = _tok(max_len=4)
  ids, mask = _sc(["great movie was absolute masterpiece"]).tokenize(tok, True)
  # no index in ids should exceed vocab_size
  assert (ids < tok.vocab_size()).all().item()


# --- StringColumn.tokenize() with multiple rows ---

def test_tokenize_multiple_rows_shape():
  tok = _tok(max_len=16)
  ids, mask = _sc(["great", "terrible", "wonderful", "boring"]).tokenize(tok, True)
  assert ids.shape == (4, 16)
  assert mask.shape == (4, 16)


def test_tokenize_empty_string_all_padding():
  tok = _tok(max_len=8)
  # empty input without special tokens produces no real tokens — all padding
  ids, mask = _sc([""]).tokenize(tok, False)
  assert mask[0].sum().item() == 0
  assert (ids[0] == tok.pad_id()).all().item()


# --- StringColumn.tokenize ---

def test_string_column_tokenize_shape():
  tok = _tok(max_len=16)
  sc = _sc(["great movie", "terrible film"])
  ids, mask = sc.tokenize(tok, True)
  assert ids.shape == (2, 16)
  assert mask.shape == (2, 16)


def test_string_column_tokenize_consistent_across_calls():
  # same inputs always yield the same output (determinism)
  tok = _tok(max_len=16)
  texts = ["great movie", "terrible film", "wonderful cinema"]
  ids1, mask1 = _sc(texts).tokenize(tok, True)
  ids2, mask2 = _sc(texts).tokenize(tok, True)
  assert torch.equal(ids1, ids2)
  assert torch.equal(mask1, mask2)


def test_string_column_tokenize_add_special_tokens_false():
  tok = _tok(max_len=16)
  texts = ["great movie", "terrible"]
  ids_no, mask_no = _sc(texts).tokenize(tok, False)
  ids_yes, mask_yes = _sc(texts).tokenize(tok, True)
  # without special tokens fewer real tokens per row
  assert mask_no[0].sum().item() < mask_yes[0].sum().item()


# --- def_pickle round-trip ---

def test_def_pickle_roundtrip_vocab_size():
  import torch.nn as nn
  class _M(nn.Module):
    def __init__(self, tok):
      super().__init__()
      self.tok = tok
    def forward(self, sc: torch.classes.ifed.StringColumn) -> torch.Tensor:
      ids, _ = sc.tokenize(self.tok, True)
      return ids

  tok = _tok(max_len=8)
  m = torch.jit.script(_M(tok))
  tmp = tempfile.mktemp(suffix=".pt")
  try:
    torch.jit.save(m, tmp)
    m2 = torch.jit.load(tmp)
    assert m2.tok.vocab_size() == tok.vocab_size()
  finally:
    if os.path.exists(tmp):
      os.remove(tmp)


def test_def_pickle_roundtrip_tokenize_output():
  import torch.nn as nn
  class _M(nn.Module):
    def __init__(self, tok):
      super().__init__()
      self.tok = tok
    def forward(self, sc: torch.classes.ifed.StringColumn) -> torch.Tensor:
      ids, _ = sc.tokenize(self.tok, True)
      return ids

  tok = _tok(max_len=8)
  texts = ["great movie", "boring film"]
  sc = _sc(texts)
  m = torch.jit.script(_M(tok))
  ids_before = m(sc)
  tmp = tempfile.mktemp(suffix=".pt")
  try:
    torch.jit.save(m, tmp)
    m2 = torch.jit.load(tmp)
    ids_after = m2(sc)
    assert torch.equal(ids_before, ids_after)
  finally:
    if os.path.exists(tmp):
      os.remove(tmp)


def test_def_pickle_roundtrip_pad_cls_sep_ids_preserved():
  import torch.nn as nn
  class _M(nn.Module):
    def __init__(self, tok):
      super().__init__()
      self.tok = tok
    def forward(self) -> torch.Tensor:
      return torch.tensor([
        self.tok.pad_id(),
        self.tok.token_to_id("[CLS]"),
        self.tok.token_to_id("[SEP]"),
      ])

  tok = _tok()
  m = torch.jit.script(_M(tok))
  tmp = tempfile.mktemp(suffix=".pt")
  try:
    torch.jit.save(m, tmp)
    m2 = torch.jit.load(tmp)
    ids = m2()
    assert ids[0].item() == tok.pad_id()
    assert ids[1].item() == tok.token_to_id("[CLS]")
    assert ids[2].item() == tok.token_to_id("[SEP]")
  finally:
    if os.path.exists(tmp):
      os.remove(tmp)


# --- SDK Tokenizer.from_file ---

def test_sdk_from_file_returns_custom_class():
  import ifed
  import torch
  tok = ifed.Tokenizer.from_file(_TOK_JSON, max_len=16)
  # native custom class (ScriptObject), not a Python wrapper
  assert isinstance(tok, torch.ScriptObject)
  assert tok.vocab_size() > 0


def test_sdk_from_file_vocab_size_matches_json():
  import ifed
  tok = ifed.Tokenizer.from_file(_TOK_JSON, max_len=16)
  # tokenizer.json has 44 entries in vocab
  assert tok.vocab_size() == 44


def test_sdk_from_file_pad_id():
  import ifed
  tok = ifed.Tokenizer.from_file(_TOK_JSON, max_len=16)
  assert tok.pad_id() == 0


def test_sdk_from_file_cls_id():
  import ifed
  tok = ifed.Tokenizer.from_file(_TOK_JSON, max_len=16)
  assert tok.token_to_id("[CLS]") == 2


def test_sdk_from_file_sep_id():
  import ifed
  tok = ifed.Tokenizer.from_file(_TOK_JSON, max_len=16)
  assert tok.token_to_id("[SEP]") == 3


def test_sdk_from_file_max_len_reflected_in_output_shape():
  import ifed
  tok = ifed.Tokenizer.from_file(_TOK_JSON, max_len=10)
  ids, mask = _sc(["great movie"]).tokenize(tok, True)
  assert ids.shape[1] == 10


def test_sdk_from_file_missing_path_raises():
  import ifed
  with pytest.raises((FileNotFoundError, OSError)):
    ifed.Tokenizer.from_file("/nonexistent/path/tokenizer.json", max_len=16)


# --- compile test: plan.py with self.tok scripts without error ---

def test_compile_tokenizer_plan():
  example_dir = os.path.normpath(os.path.join(
    os.path.dirname(os.path.abspath(__file__)),
    "../../../../../examples/pytorch-text-classification",
  ))
  plan_path = os.path.join(example_dir, "plan.py")
  r = subprocess.run(
    [sys.executable, plan_path],
    capture_output=True, text=True,
    timeout=120, env={**os.environ},
    cwd=example_dir,
  )
  assert r.returncode == 0, r.stderr
