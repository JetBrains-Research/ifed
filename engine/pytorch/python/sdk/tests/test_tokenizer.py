import json
import os
import subprocess
import sys
import tempfile
import textwrap

import pytest
import torch

from ifed_agent_abi import get_library
get_library()

from helpers import string_column as _sc

Tokenizer = torch.classes.ifed.Tokenizer

# tests/ → sdk/ → python/ → pytorch/ → engine/ → repo root
_TOK_JSON = os.path.normpath(os.path.join(
  os.path.dirname(os.path.abspath(__file__)),
  "../../../../../examples/pytorch-text-session/tokenizer.json",
))


def _tok(max_len: int = 16) -> "torch.classes.ifed.Tokenizer":
  with open(_TOK_JSON, "r", encoding="utf-8") as f:
    blob = f.read()
  return Tokenizer(blob, max_len)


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


@pytest.mark.parametrize("failure, reason", [
  ("syntax", "TOKENIZER_CONFIG_INVALID"),
  ("schema", "TOKENIZER_CONFIG_INVALID"),
  ("unknown_model", "TOKENIZER_CONFIG_INVALID"),
  ("utf8", "TOKENIZER_INVALID_UTF8"),
  ("encoding", "TOKENIZER_ENCODE_FAILED"),
  ("length", "TOKENIZER_CONFIG_INVALID"),
])
def test_tokenizer_errors_preserve_process_and_hide_input(failure, reason):
  script = textwrap.dedent("""
    import json
    import resource
    import sys
    import torch
    from ifed_agent_abi import get_library

    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))
    get_library()
    Tokenizer = torch.classes.ifed.Tokenizer
    StringColumn = torch.classes.ifed.StringColumn
    failure, reason, config_path = sys.argv[1:]
    private = "PRIVATE_TOKENIZER_SENTINEL"
    with open(config_path) as f:
      config = f.read()
    healthy = Tokenizer(config, 16)

    def column(raw):
      return StringColumn.from_raw(
        torch.tensor([0, len(raw)]),
        torch.tensor(list(raw), dtype=torch.uint8),
      )

    try:
      if failure == "syntax":
        Tokenizer(private, 16)
      elif failure == "schema":
        Tokenizer("{}", 16)
      elif failure == "unknown_model":
        Tokenizer(json.dumps({"model": {"type": private}}), 16)
      elif failure == "utf8":
        column(b"\\xff" + private.encode()).tokenize(healthy, False)
      elif failure == "length":
        column(private.encode()).tokenize(Tokenizer(config, 1), True)
      elif failure == "encoding":
        config = json.dumps({"model": {
          "type": "WordLevel", "vocab": {"[PAD]": 0, "hello": 1}, "unk_token": private,
        }})
        broken = Tokenizer(config, 16)
        column(private.encode()).tokenize(broken, False)
    except RuntimeError as error:
      assert reason in str(error), str(error)
      assert private not in str(error), str(error)
    else:
      raise AssertionError("Expected a tokenizer error")

    if failure == "encoding":
      ids, mask = column(b"hello").tokenize(broken, False)
      assert ids[0, 0].item() == 1 and mask.sum().item() == 1
    ids, mask = column(b"great").tokenize(healthy, False)
    assert ids[0, 0].item() == healthy.token_to_id("great")
    assert mask.sum().item() == 1
    print("recovered")
  """)
  result = subprocess.run(
    [sys.executable, "-c", script, failure, reason, _TOK_JSON],
    capture_output=True, text=True, timeout=30,
  )
  assert result.returncode == 0, result.stderr
  assert result.stdout.strip() == "recovered"
  assert "PRIVATE_TOKENIZER_SENTINEL" not in result.stderr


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


@pytest.mark.parametrize("direction", [None, "Right", "Left"])
def test_def_pickle_roundtrip_tokenize_output(direction, tmp_path):
  import torch.nn as nn
  class _M(nn.Module):
    def __init__(self, tok):
      super().__init__()
      self.tok = tok
    def forward(self, sc: torch.classes.ifed.StringColumn) -> tuple[torch.Tensor, torch.Tensor]:
      return sc.tokenize(self.tok, True)

  with open(_TOK_JSON) as f:
    config = json.load(f)
  if direction is not None:
    config["padding"] = {
      "strategy": {"Fixed": 8}, "direction": direction, "pad_to_multiple_of": 8,
      "pad_id": 1, "pad_type_id": 0, "pad_token": "[UNK]",
    }
  tok = Tokenizer(json.dumps(config), 4)
  sc = _sc(["great movie terrible boring", "great"])
  model = torch.jit.script(_M(tok))
  path = str(tmp_path / "model.pt")
  torch.jit.save(model, path)
  restored = torch.jit.load(path)
  pad = 0 if direction is None else 1
  short_ids = [pad, 2, 25, 3] if direction == "Left" else [2, 25, 3, pad]
  short_mask = [0, 1, 1, 1] if direction == "Left" else [1, 1, 1, 0]
  for candidate in (model, restored):
    ids, mask = candidate(sc)
    assert ids.tolist() == [[2, 25, 17, 3], short_ids]
    assert mask.tolist() == [[1, 1, 1, 1], short_mask]
    assert candidate.tok.pad_id() == pad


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


@pytest.mark.parametrize("special", [True, False])
@pytest.mark.parametrize("texts", [[None, "", "hello"], [None, None], []])
def test_null_text_is_padding_and_empty_text_is_encoded(special, texts):
  tok = _tok()
  ds = torch.classes.ifed.Dataset.create(
    {}, {"text": _sc([v or "" for v in texts])},
    {"text": torch.tensor([v is None for v in texts], dtype=torch.bool)}, [])
  ids, attention = ds.get_string("text").tokenize(tok, special)
  assert ids.shape == attention.shape == (len(texts), 16)
  for i, text in enumerate(texts):
    if text is None:
      assert ids[i].tolist() == [tok.pad_id()] * 16
      assert attention[i].tolist() == [0] * 16
    else:
      expected_ids, expected_attention = _sc([text]).tokenize(tok, special)
      assert torch.equal(ids[i], expected_ids[0])
      assert torch.equal(attention[i], expected_attention[0])
      if text == "" and special:
        assert attention[i].sum().item() == 2


@pytest.mark.parametrize("special, expected", [
  (True, ["[CLS]", "great", "movie", "[SEP]"]),
  (False, ["great", "movie", "terrible", "boring"]),
])
@pytest.mark.parametrize("direction", ["Right", "Left"])
def test_truncation_preserves_special_tokens_and_direction(special, expected, direction):
  with open(_TOK_JSON) as f:
    config = json.load(f)
  config["truncation"] = {
    "direction": direction, "max_length": 20, "strategy": "LongestFirst", "stride": 10,
  }
  tok = Tokenizer(json.dumps(config), 4)
  ids, mask = _sc(["great movie terrible boring wonderful"]).tokenize(tok, special)
  if direction == "Left":
    expected = (["[CLS]", "boring", "wonderful", "[SEP]"] if special else
                ["movie", "terrible", "boring", "wonderful"])
  assert ids.tolist() == [[tok.token_to_id(token) for token in expected]]
  assert mask.tolist() == [[1, 1, 1, 1]]


@pytest.mark.parametrize("direction", ["Right", "Left"])
@pytest.mark.parametrize("strategy", [{"Fixed": 2}, {"Fixed": 16}, "BatchLongest"])
@pytest.mark.parametrize("special", [True, False])
@pytest.mark.parametrize("pad_token, pad_id", [("[PAD]", 0), ("[UNK]", 1)])
def test_configured_padding_uses_exact_width_and_attention(direction, strategy, special, pad_token, pad_id):
  with open(_TOK_JSON) as f:
    config = json.load(f)
  config["padding"] = {
    "strategy": strategy, "direction": direction, "pad_to_multiple_of": 8,
    "pad_id": pad_id, "pad_type_id": 0, "pad_token": pad_token,
  }
  tok = Tokenizer(json.dumps(config), 5)
  assert tok.pad_id() == pad_id
  ids, mask = _sc(["great"]).tokenize(tok, special)
  real = [2, 25, 3] if special else [25]
  pads = [pad_id] * (5 - len(real))
  attention = [1] * len(real)
  zeros = [0] * len(pads)
  assert ids.tolist() == [real + pads if direction == "Right" else pads + real]
  assert mask.tolist() == [attention + zeros if direction == "Right" else zeros + attention]
  ds = torch.classes.ifed.Dataset.create(
    {}, {"text": _sc([""])}, {"text": torch.tensor([True])}, [])
  null_ids, null_mask = ds.get_string("text").tokenize(tok, special)
  assert null_ids.tolist() == [[pad_id] * 5]
  assert null_mask.tolist() == [[0] * 5]


def test_length_smaller_than_special_tokens_is_safe_and_recovers():
  tok = _tok(max_len=1)
  with pytest.raises(RuntimeError, match="TOKENIZER_CONFIG_INVALID"):
    _sc(["great movie"]).tokenize(tok, True)
  ids, mask = _sc(["great movie"]).tokenize(tok, False)
  assert ids.tolist() == [[25]]
  assert mask.tolist() == [[1]]


@pytest.mark.parametrize("text", ["", "great movie"])
def test_length_equal_to_special_tokens(text):
  tok = _tok(max_len=2)
  ids, mask = _sc([text]).tokenize(tok, True)
  assert ids.tolist() == [[2, 3]]
  assert mask.tolist() == [[1, 1]]


def test_truncation_without_serialized_settings_keeps_sep():
  tok = _tok(max_len=4)
  ids, mask = _sc(["great great great great"]).tokenize(tok, True)
  assert ids.tolist() == [[2, 25, 25, 3]]
  assert mask.tolist() == [[1, 1, 1, 1]]


def test_literal_pad_token_is_not_masked_as_inserted_padding():
  tok = _tok(max_len=3)
  ids, mask = _sc(["[PAD]"]).tokenize(tok, False)
  assert ids.tolist() == [[0, 0, 0]]
  assert mask.tolist() == [[1, 0, 0]]
