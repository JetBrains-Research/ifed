# Cross-impl parity: same fixtures + manifest.json as ConfigValidateTest.kt, validated here with jsonschema.

import json
import os

import pytest
from jsonschema import Draft202012Validator
from jsonschema.exceptions import ValidationError

SCHEMA_PATH = os.path.join(
  os.path.dirname(__file__), "..", "..", "..", "contract", "config.schema.json"
)
CORPUS_DIR = os.path.join(
  os.path.dirname(__file__), "..", "..", "..", "contract", "conformance"
)

with open(SCHEMA_PATH) as _f:
  SCHEMA = json.load(_f)

VALIDATOR = Draft202012Validator(SCHEMA)

with open(os.path.join(CORPUS_DIR, "manifest.json")) as _f:
  MANIFEST = json.load(_f)


def _load(filename):
  with open(os.path.join(CORPUS_DIR, filename)) as f:
    return json.load(f)


@pytest.mark.parametrize("filename,verdict", sorted(MANIFEST.items()))
def test_corpus_fixture_matches_manifest_verdict(filename, verdict):
  config = _load(filename)
  if verdict == "accept":
    VALIDATOR.validate(config)
  elif verdict == "reject":
    with pytest.raises(ValidationError):
      VALIDATOR.validate(config)
  else:
    pytest.fail(f"manifest.json: unknown verdict '{verdict}' for {filename}")


def test_manifest_covers_both_verdicts():
  verdicts = set(MANIFEST.values())
  assert verdicts == {"accept", "reject"}
