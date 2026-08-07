import pytest
from ifed.config import (
  EvalStage,
  FederateConfig,
  FederatedModel,
  Flow,
  Optimizer,
  TrainEvaluate,
  _validate_flow,
)


# --- EvalStage bitmask ---

def test_evalstage_before_train_value():
  assert int(EvalStage.BEFORE_TRAIN) == 1


def test_evalstage_after_epoch_value():
  assert int(EvalStage.AFTER_EPOCH) == 2


def test_evalstage_after_train_value():
  assert int(EvalStage.AFTER_TRAIN) == 4


def test_evalstage_combined_all():
  combined = EvalStage.BEFORE_TRAIN | EvalStage.AFTER_EPOCH | EvalStage.AFTER_TRAIN
  assert int(combined) == 7


def test_evalstage_combined_two():
  combined = EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN
  assert int(combined) == 5


def test_evalstage_is_intflag():
  from enum import IntFlag
  assert isinstance(EvalStage.BEFORE_TRAIN, IntFlag)


# --- Optimizer.Sgd ---

def test_sgd_default_params():
  opt = Optimizer.Sgd()
  assert opt.lr == 0.01
  assert opt.momentum == 0.0
  assert opt.weight_decay == 0.0


def test_sgd_custom_params():
  opt = Optimizer.Sgd(lr=0.1, momentum=0.9, weight_decay=1e-4)
  assert opt.lr == 0.1
  assert opt.momentum == 0.9
  assert opt.weight_decay == 1e-4


def test_sgd_to_json():
  opt = Optimizer.Sgd(lr=0.05, momentum=0.8, weight_decay=0.001)
  j = opt._to_json()
  assert j["type"] == "sgd"
  assert j["lr"] == 0.05
  assert j["params"]["momentum"] == 0.8
  assert j["params"]["weight_decay"] == 0.001


def test_sgd_to_json_keys():
  j = Optimizer.Sgd()._to_json()
  assert set(j.keys()) == {"type", "lr", "params"}
  assert set(j["params"].keys()) == {"momentum", "weight_decay"}


# --- Optimizer.Adam ---

def test_adam_default_params():
  opt = Optimizer.Adam()
  assert opt.lr == 0.001
  assert opt.beta1 == 0.9
  assert opt.beta2 == 0.999
  assert opt.weight_decay == 0.0


def test_adam_to_json():
  opt = Optimizer.Adam(lr=0.002, beta1=0.85, beta2=0.99, weight_decay=0.01)
  j = opt._to_json()
  assert j["type"] == "adam"
  assert j["lr"] == 0.002
  assert j["params"]["beta1"] == 0.85
  assert j["params"]["beta2"] == 0.99
  assert j["params"]["weight_decay"] == 0.01


def test_adam_to_json_keys():
  j = Optimizer.Adam()._to_json()
  assert set(j.keys()) == {"type", "lr", "params"}
  assert set(j["params"].keys()) == {"beta1", "beta2", "weight_decay"}


# --- Optimizer.AdamW ---

def test_adamw_default_params():
  opt = Optimizer.AdamW()
  assert opt.lr == 0.001
  assert opt.weight_decay == 0.01


def test_adamw_to_json_type():
  j = Optimizer.AdamW()._to_json()
  assert j["type"] == "adamw"


def test_adamw_to_json_params_keys():
  j = Optimizer.AdamW()._to_json()
  assert set(j["params"].keys()) == {"beta1", "beta2", "weight_decay"}


# --- Flow.Train._to_json() ---

def test_flow_train_to_json_kind():
  f = Flow.Train(optimizer=Optimizer.Sgd())
  assert f._to_json()["kind"] == "train"


def test_flow_train_to_json_defaults():
  f = Flow.Train(optimizer=Optimizer.Sgd())
  j = f._to_json()
  assert j["local_epochs"] == 1
  assert j["shuffle"] is True


def test_flow_train_to_json_no_evaluate_key_when_absent():
  f = Flow.Train(optimizer=Optimizer.Sgd())
  assert "evaluate" not in f._to_json()


def test_flow_train_to_json_includes_evaluate_when_present():
  ev = TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2)
  f = Flow.Train(optimizer=Optimizer.Sgd(), evaluate=ev)
  j = f._to_json()
  assert "evaluate" in j
  assert j["evaluate"]["stage"] == int(EvalStage.AFTER_TRAIN)
  assert j["evaluate"]["dataset_frac"] == 0.2


def test_flow_train_to_json_optimizer_none():
  f = Flow.Train(optimizer=None, local_epochs=1)
  j = f._to_json()
  assert j["optimizer"] is None


def test_flow_train_to_json_optimizer_present():
  opt = Optimizer.Adam(lr=0.01)
  f = Flow.Train(optimizer=opt)
  j = f._to_json()
  assert j["optimizer"] == opt._to_json()


# --- Flow.Evaluate._to_json() ---

def test_flow_evaluate_to_json_kind():
  f = Flow.Evaluate()
  assert f._to_json() == {"kind": "evaluate"}


# --- _validate_flow ---

def test_validate_flow_evaluate_always_passes():
  _validate_flow(Flow.Evaluate())


def test_validate_flow_train_with_optimizer_any_epochs():
  _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), local_epochs=5))


def test_validate_flow_train_with_optimizer_one_epoch_passes():
  _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), local_epochs=1))


def test_validate_flow_train_with_optimizer_zero_epochs_raises():
  with pytest.raises(ValueError, match="local_epochs"):
    _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), local_epochs=0))


def test_validate_flow_train_with_optimizer_negative_epochs_raises():
  with pytest.raises(ValueError, match="local_epochs"):
    _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), local_epochs=-5))


def test_validate_flow_zero_epochs_error_reports_the_value_as_written():
  with pytest.raises(ValueError, match="-0.5"):
    _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), local_epochs=-0.5))


def test_validate_flow_train_fedsgd_one_epoch_passes():
  _validate_flow(Flow.Train(optimizer=None, local_epochs=1))


def test_validate_flow_fedsgd_multiple_epochs_raises():
  with pytest.raises(ValueError, match="FedSGD"):
    _validate_flow(Flow.Train(optimizer=None, local_epochs=2))


def test_validate_flow_fedsgd_zero_epochs_raises_epoch_bound_not_fedsgd_message():
  with pytest.raises(ValueError, match=r">= 1") as exc_info:
    _validate_flow(Flow.Train(optimizer=None, local_epochs=0))
  assert "FedSGD" not in str(exc_info.value)


def test_validate_flow_evaluate_dataset_frac_at_zero_raises():
  ev = TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.0)
  with pytest.raises(ValueError, match="dataset_frac"):
    _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), evaluate=ev))


def test_validate_flow_evaluate_dataset_frac_at_one_raises():
  ev = TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=1.0)
  with pytest.raises(ValueError, match="dataset_frac"):
    _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), evaluate=ev))


def test_validate_flow_evaluate_dataset_frac_negative_raises():
  ev = TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=-0.1)
  with pytest.raises(ValueError, match="dataset_frac"):
    _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), evaluate=ev))


def test_validate_flow_evaluate_dataset_frac_in_range_passes():
  ev = TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2)
  _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), evaluate=ev))


def test_validate_flow_evaluate_stage_zero_raises():
  ev = TrainEvaluate(stage=EvalStage(0), dataset_frac=0.2)
  with pytest.raises(ValueError, match="stage"):
    _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), evaluate=ev))


def test_validate_flow_evaluate_stage_seven_passes():
  all_stages = EvalStage.BEFORE_TRAIN | EvalStage.AFTER_EPOCH | EvalStage.AFTER_TRAIN
  ev = TrainEvaluate(stage=all_stages, dataset_frac=0.1)
  _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), evaluate=ev))


def test_validate_flow_evaluate_stage_above_seven_raises():
  ev = TrainEvaluate(stage=EvalStage(8), dataset_frac=0.2)
  with pytest.raises(ValueError, match="stage"):
    _validate_flow(Flow.Train(optimizer=Optimizer.Sgd(), evaluate=ev))


# --- FederateConfig creation ---

def test_federate_config_accepts_flow_train():
  cfg = FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd()))
  assert isinstance(cfg.flow, Flow.Train)


def test_federate_config_accepts_flow_evaluate():
  cfg = FederateConfig(flow=Flow.Evaluate())
  assert isinstance(cfg.flow, Flow.Evaluate)


def test_federate_config_rejects_invalid_flow():
  with pytest.raises(TypeError, match="Flow.Train"):
    FederateConfig(flow="invalid")


def test_federate_config_rejects_none_flow():
  with pytest.raises(TypeError):
    FederateConfig(flow=None)


def test_federate_config_default_batch_size():
  cfg = FederateConfig(flow=Flow.Evaluate())
  assert cfg.batch_size is None


def test_federate_config_custom_batch_size():
  cfg = FederateConfig(flow=Flow.Evaluate(), batch_size=64)
  assert cfg.batch_size == 64


def test_federate_config_validate_flow_called_on_init():
  with pytest.raises(ValueError):
    FederateConfig(flow=Flow.Train(optimizer=None, local_epochs=3))


def test_federate_config_rejects_zero_local_epochs():
  with pytest.raises(ValueError, match="local_epochs"):
    FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(), local_epochs=0))


# --- FederateConfig._to_json() ---

def test_federate_config_to_json_contains_flow():
  cfg = FederateConfig(flow=Flow.Evaluate())
  j = cfg._to_json()
  assert j["flow"] == {"kind": "evaluate"}


def test_federate_config_to_json_contains_batch_size():
  cfg = FederateConfig(flow=Flow.Evaluate(), batch_size=16)
  assert cfg._to_json()["batch_size"] == 16


def test_federate_config_to_json_keys():
  cfg = FederateConfig(flow=Flow.Evaluate(), batch_size=16)
  j = cfg._to_json()
  assert set(j.keys()) == {"flow", "batch_size"}


def test_federate_config_to_json_full():
  cfg = FederateConfig(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=8)
  j = cfg._to_json()
  assert j["flow"]["kind"] == "train"
  assert j["batch_size"] == 8


# --- Flow.Collect ---

def test_flow_collect_to_json():
  f = Flow.Collect()
  assert f._to_json() == {"kind": "collect"}


def test_federate_config_collect():
  cfg = FederateConfig(flow=Flow.Collect())
  assert isinstance(cfg.flow, Flow.Collect)


def test_validate_flow_collect_always_passes():
  _validate_flow(Flow.Collect())


def test_federate_config_rejects_invalid_flow_message():
  with pytest.raises(TypeError, match="Flow.Collect"):
    FederateConfig(flow="invalid")


def test_federated_model_collect():
  class M(FederatedModel):
    def __init__(self):
      super().__init__(flow=Flow.Collect())
  from ifed.config import _federated_configs
  m = M()
  cfg = _federated_configs.get(type(m))
  assert cfg is not None
  assert isinstance(cfg.flow, Flow.Collect)
