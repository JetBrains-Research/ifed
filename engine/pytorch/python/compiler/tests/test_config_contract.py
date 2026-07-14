"""Producer-conformance corpus: real emitted config.json validated against config.schema.json (the oracle)."""

import json
import os

import pytest
from jsonschema import Draft202012Validator

from ifed._contract import CONTRACT_MAJOR
from ifed.config import (
  EvalStage,
  FederateConfig,
  Flow,
  Optimizer,
  TrainEvaluate,
)
from ifed.types import Dataset, Float, Integer, _DatasetMeta, _FieldDescriptor
from ifed_compiler.plan import _extract_config

SCHEMA_PATH = os.path.join(
  os.path.dirname(__file__), "..", "..", "..", "contract", "config.schema.json"
)

with open(SCHEMA_PATH) as _f:
  SCHEMA = json.load(_f)

VALIDATOR = Draft202012Validator(SCHEMA)
DTYPE_ENUM = set(SCHEMA["$defs"]["dtype"]["enum"])


class Apple(Dataset):
  a = Float()
  b = Integer()


class Zebra(Dataset):
  z = Float()


def _all_dtypes_dataset():
  ns = {"f_" + dt: _FieldDescriptor(dt) for dt in sorted(DTYPE_ENUM)}
  ns["vec"] = _FieldDescriptor("float32", shape=(4,))
  return _DatasetMeta("AllDtypes", (Dataset,), ns)


AllDtypes = _all_dtypes_dataset()


def _sources(*classes):
  return [(cls.__name__.lower(), cls.__name__, cls) for cls in classes]


def _emit(config, source_datasets, model_class_name):
  cfg = _extract_config(config, source_datasets)
  cfg["model_class"] = model_class_name
  return cfg


def _build_corpus():
  rows = [
    (
      "train_sgd_multi",
      FederateConfig(
        flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.05, momentum=0.9, weight_decay=1e-4)),
        batch_size=32,
      ),
      # declaration order Zebra-then-Apple is NOT alphabetical (proves order emission)
      [("z", Zebra.__name__, Zebra), ("a", Apple.__name__, Apple)],
      "MultiModel",
    ),
    (
      "train_adam_eval_alldtypes",
      FederateConfig(
        flow=Flow.Train(
          optimizer=Optimizer.Adam(lr=0.001),
          evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2),
        ),
        batch_size=64,
      ),
      _sources(AllDtypes),
      "AdamModel",
    ),
    (
      "train_adamw",
      FederateConfig(flow=Flow.Train(optimizer=Optimizer.AdamW()), batch_size=16),
      _sources(Apple),
      "AdamWModel",
    ),
    (
      "train_fedsgd_full",
      FederateConfig(flow=Flow.Train(optimizer=None, local_epochs=1), batch_size=None),
      _sources(Apple),
      "FedSgdModel",
    ),
    (
      "evaluate",
      FederateConfig(flow=Flow.Evaluate(), batch_size=8),
      _sources(Apple),
      "EvalModel",
    ),
    (
      "collect_full",
      FederateConfig(flow=Flow.Collect(), batch_size=None),
      _sources(Apple),
      "CollectModel",
    ),
  ]
  return [(label, _emit(cfg, ds, mc)) for label, cfg, ds, mc in rows]


CORPUS = _build_corpus()
CORPUS_BY_LABEL = dict(CORPUS)


@pytest.mark.parametrize("label,config", CORPUS, ids=[c[0] for c in CORPUS])
def test_emitted_config_is_schema_conformant(label, config):
  VALIDATOR.validate(config)


def test_every_emitted_config_stamps_contract_major():
  for label, config in CORPUS:
    assert config["contract_major"] == CONTRACT_MAJOR, label


def test_datasets_preserve_non_alphabetical_declaration_order():
  keys = list(CORPUS_BY_LABEL["train_sgd_multi"]["datasets"].keys())
  assert keys == ["Zebra", "Apple"]
  assert keys != sorted(keys)
