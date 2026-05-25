import pytest
from typing import NamedTuple

from ifed_compiler.duck import (
  is_dataset_meta,
  validate_federate_config,
  is_flow_train,
  validate_agent_state_class,
)


class _DatasetMeta(type):
  pass


class FakeDataset(metaclass=_DatasetMeta):
  pass


class RegularClass:
  pass


# --- is_dataset_meta ---

def test_is_dataset_meta_true_for_class_with_dataset_metaclass():
  assert is_dataset_meta(FakeDataset) is True


def test_is_dataset_meta_false_for_regular_class():
  assert is_dataset_meta(RegularClass) is False


def test_is_dataset_meta_false_for_non_class():
  assert is_dataset_meta(42) is False


def test_is_dataset_meta_false_for_none():
  assert is_dataset_meta(None) is False


def test_is_dataset_meta_false_for_builtin_type():
  assert is_dataset_meta(int) is False


# --- validate_federate_config ---

class FakeFlow:
  def _to_json(self):
    return {}


class FakeConfig:
  flow = FakeFlow()
  batch_size = 32


def test_validate_federate_config_passes_for_valid_config():
  validate_federate_config(FakeConfig())


def test_validate_federate_config_raises_when_flow_missing():
  class NoFlow:
    batch_size = 32

  with pytest.raises(ValueError, match="missing 'flow'"):
    validate_federate_config(NoFlow())


def test_validate_federate_config_raises_when_batch_size_missing():
  class NoBS:
    flow = FakeFlow()

  with pytest.raises(ValueError, match="missing 'batch_size'"):
    validate_federate_config(NoBS())


def test_validate_federate_config_raises_when_flow_has_no_to_json():
  class BadFlow:
    pass

  class Config:
    flow = BadFlow()
    batch_size = 32

  with pytest.raises(ValueError, match="_to_json"):
    validate_federate_config(Config())


def test_validate_federate_config_raises_when_to_json_not_callable():
  class BadFlow:
    _to_json = "not_callable"

  class Config:
    flow = BadFlow()
    batch_size = 32

  with pytest.raises(ValueError, match="_to_json"):
    validate_federate_config(Config())


# --- is_flow_train ---

class Flow:
  class Train:
    def _to_json(self):
      return {}

  class Evaluate:
    def _to_json(self):
      return {}


def test_is_flow_train_true_for_flow_train_instance():
  assert is_flow_train(Flow.Train()) is True


def test_is_flow_train_false_for_flow_evaluate_instance():
  assert is_flow_train(Flow.Evaluate()) is False


def test_is_flow_train_false_for_unrelated_class():
  class Train:
    pass
  assert is_flow_train(Train()) is False


# --- validate_agent_state_class ---

class ValidState(NamedTuple):
  x: int
  y: float


def test_validate_agent_state_class_passes_for_named_tuple():
  validate_agent_state_class(ValidState)


def test_validate_agent_state_class_raises_for_regular_class():
  class NotNamedTuple:
    x: int

  with pytest.raises(ValueError, match="NamedTuple"):
    validate_agent_state_class(NotNamedTuple)


def test_validate_agent_state_class_raises_for_dict():
  with pytest.raises(ValueError, match="NamedTuple"):
    validate_agent_state_class(dict)


def test_validate_agent_state_class_raises_for_plain_tuple():
  with pytest.raises(ValueError, match="NamedTuple"):
    validate_agent_state_class(tuple)


def test_validate_agent_state_class_raises_for_instance_not_class():
  with pytest.raises(ValueError, match="NamedTuple"):
    validate_agent_state_class(ValidState(x=1, y=2.0))


def test_validate_agent_state_class_raises_for_string():
  with pytest.raises(ValueError, match="NamedTuple"):
    validate_agent_state_class("NotAClass")
