import pytest
from typing import NamedTuple

from ifed_compiler._duck import (
  is_dataset_meta,
  is_dataset_class,
  is_field_descriptor,
  is_state_descriptor,
  validate_federate_config,
  is_flow_train,
  is_flow_evaluate,
  validate_flow,
  validate_agent_state_class,
)


# --- Fake metaclass / dataset helpers ---

class _DatasetMeta(type):
  pass


class FakeDataset(metaclass=_DatasetMeta):
  @classmethod
  def _get_fields(cls):
    return []


class FakeDatasetNoGetFields(metaclass=_DatasetMeta):
  pass


class RegularClass:
  pass


class Field:
  pass


class State:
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


# --- is_dataset_class ---

def test_is_dataset_class_true_when_meta_and_get_fields_callable():
  assert is_dataset_class(FakeDataset) is True


def test_is_dataset_class_false_when_meta_but_no_get_fields():
  assert is_dataset_class(FakeDatasetNoGetFields) is False


def test_is_dataset_class_false_for_regular_class():
  assert is_dataset_class(RegularClass) is False


def test_is_dataset_class_false_when_get_fields_not_callable():
  class WithNonCallableGetFields(metaclass=_DatasetMeta):
    _get_fields = "not_callable"

  assert is_dataset_class(WithNonCallableGetFields) is False


# --- is_field_descriptor ---

def test_is_field_descriptor_true_for_field_named_type():
  obj = Field()
  assert is_field_descriptor(obj) is True


def test_is_field_descriptor_false_for_state():
  obj = State()
  assert is_field_descriptor(obj) is False


def test_is_field_descriptor_false_for_plain_object():
  assert is_field_descriptor(object()) is False


def test_is_field_descriptor_false_for_string():
  assert is_field_descriptor("Field") is False


# --- is_state_descriptor ---

def test_is_state_descriptor_true_for_state_named_type():
  obj = State()
  assert is_state_descriptor(obj) is True


def test_is_state_descriptor_false_for_field():
  obj = Field()
  assert is_state_descriptor(obj) is False


def test_is_state_descriptor_false_for_plain_object():
  assert is_state_descriptor(object()) is False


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


# --- is_flow_train / is_flow_evaluate ---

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


def test_is_flow_evaluate_true_for_flow_evaluate_instance():
  assert is_flow_evaluate(Flow.Evaluate()) is True


def test_is_flow_evaluate_false_for_flow_train_instance():
  assert is_flow_evaluate(Flow.Train()) is False


def test_is_flow_evaluate_false_for_unrelated_class():
  class Evaluate:
    pass
  assert is_flow_evaluate(Evaluate()) is False


# --- validate_flow ---

class ValidTrain:
  __qualname__ = "Flow.Train"

  def __init__(self, optimizer=None, local_epochs=1, evaluate=None):
    self.optimizer = optimizer
    self.local_epochs = local_epochs
    self.evaluate = evaluate

  def _to_json(self):
    return {}


class FakeEvaluateFlow:
  __qualname__ = "Flow.Evaluate"

  def _to_json(self):
    return {}


class FakeTrainEvaluate:
  def __init__(self, dataset_frac, stage=1):
    self.dataset_frac = dataset_frac
    self.stage = stage


def test_validate_flow_passes_for_evaluate_flow():
  validate_flow(FakeEvaluateFlow())


def test_validate_flow_passes_for_train_with_optimizer_and_multiple_epochs():
  class FakeOptimizer:
    pass

  flow = ValidTrain(optimizer=FakeOptimizer(), local_epochs=5)
  validate_flow(flow)


def test_validate_flow_passes_for_fedsgd_with_one_epoch():
  flow = ValidTrain(optimizer=None, local_epochs=1)
  validate_flow(flow)


def test_validate_flow_raises_for_fedsgd_multiple_epochs():
  flow = ValidTrain(optimizer=None, local_epochs=3)
  with pytest.raises(ValueError, match="FedSGD"):
    validate_flow(flow)


def test_validate_flow_passes_for_train_with_valid_evaluate():
  ev = FakeTrainEvaluate(dataset_frac=0.2, stage=1)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  validate_flow(flow)


def test_validate_flow_raises_when_evaluate_frac_is_zero():
  ev = FakeTrainEvaluate(dataset_frac=0.0, stage=1)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  with pytest.raises(ValueError, match="dataset_frac"):
    validate_flow(flow)


def test_validate_flow_raises_when_evaluate_frac_is_one():
  ev = FakeTrainEvaluate(dataset_frac=1.0, stage=1)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  with pytest.raises(ValueError, match="dataset_frac"):
    validate_flow(flow)


def test_validate_flow_raises_when_evaluate_frac_exceeds_one():
  ev = FakeTrainEvaluate(dataset_frac=1.5, stage=1)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  with pytest.raises(ValueError, match="dataset_frac"):
    validate_flow(flow)


def test_validate_flow_raises_when_evaluate_frac_is_negative():
  ev = FakeTrainEvaluate(dataset_frac=-0.1, stage=1)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  with pytest.raises(ValueError, match="dataset_frac"):
    validate_flow(flow)


def test_validate_flow_raises_when_stage_is_zero():
  ev = FakeTrainEvaluate(dataset_frac=0.5, stage=0)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  with pytest.raises(ValueError, match="stage"):
    validate_flow(flow)


def test_validate_flow_raises_when_stage_exceeds_seven():
  ev = FakeTrainEvaluate(dataset_frac=0.5, stage=8)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  with pytest.raises(ValueError, match="stage"):
    validate_flow(flow)


def test_validate_flow_passes_for_stage_boundary_one():
  ev = FakeTrainEvaluate(dataset_frac=0.5, stage=1)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  validate_flow(flow)


def test_validate_flow_passes_for_stage_boundary_seven():
  ev = FakeTrainEvaluate(dataset_frac=0.5, stage=7)
  flow = ValidTrain(optimizer=None, local_epochs=1, evaluate=ev)
  validate_flow(flow)


def test_validate_flow_raises_for_unknown_flow_type():
  class WeirdFlow:
    def _to_json(self):
      return {}

  with pytest.raises(ValueError, match="Unknown flow type"):
    validate_flow(WeirdFlow())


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
