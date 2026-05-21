from dataclasses import dataclass
from enum import IntFlag
from typing import Optional, Union

import torch


class EvalStage(IntFlag):
  BEFORE_TRAIN = 1
  AFTER_EPOCH = 2
  AFTER_TRAIN = 4


class _OptimizerBase:
  _type = ""
  def _to_json(self) -> dict: raise NotImplementedError


class _Sgd(_OptimizerBase):
  _type = "sgd"

  def __init__(self, lr: float = 0.01, momentum: float = 0.0, weight_decay: float = 0.0):
    self.lr = lr
    self.momentum = momentum
    self.weight_decay = weight_decay

  def _to_json(self) -> dict:
    return {
      "type": self._type,
      "lr": self.lr,
      "params": {"momentum": self.momentum, "weight_decay": self.weight_decay},
    }


class _Adam(_OptimizerBase):
  _type = "adam"

  def __init__(self, lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.0):
    self.lr = lr
    self.beta1 = beta1
    self.beta2 = beta2
    self.weight_decay = weight_decay

  def _to_json(self) -> dict:
    return {
      "type": self._type,
      "lr": self.lr,
      "params": {"beta1": self.beta1, "beta2": self.beta2, "weight_decay": self.weight_decay},
    }


class _AdamW(_OptimizerBase):
  _type = "adamw"

  def __init__(self, lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.01):
    self.lr = lr
    self.beta1 = beta1
    self.beta2 = beta2
    self.weight_decay = weight_decay

  def _to_json(self) -> dict:
    return {
      "type": self._type,
      "lr": self.lr,
      "params": {"beta1": self.beta1, "beta2": self.beta2, "weight_decay": self.weight_decay},
    }


class Optimizer:
  """Available optimizers. Usage: ``Optimizer.Sgd(lr=0.01)``."""
  Sgd = _Sgd
  Adam = _Adam
  AdamW = _AdamW


class Flow:
  """Training flow selector for ``FederateConfig(flow=...)``.

  ``federate()`` must be pure — the framework may invoke it more than once
  per iteration; non-determinism desyncs trainer-vs-dump mode and corrupts
  aggregated state.
  """

  @dataclass
  class Train:
    optimizer: Optional[_OptimizerBase] = None
    local_epochs: int = 1
    shuffle: bool = True
    evaluate: Optional["Flow.Train.Evaluate"] = None

    @dataclass
    class Evaluate:
      stage: "EvalStage"
      dataset_frac: float

    def _to_json(self) -> dict:
      result = {
        "kind": "train",
        "optimizer": self.optimizer._to_json() if self.optimizer is not None else None,
        "local_epochs": int(self.local_epochs),
        "shuffle": bool(self.shuffle),
      }
      if self.evaluate is not None:
        result["evaluate"] = {
          "stage": int(self.evaluate.stage),
          "dataset_frac": float(self.evaluate.dataset_frac),
        }
      return result

  @dataclass
  class Evaluate:
    """One no-grad forward pass; no SGD."""

    def _to_json(self) -> dict:
      return {"kind": "evaluate"}


_DTYPE_MAP = {
  torch.float32: "float32",
  torch.float64: "float64",
  torch.int32: "int32",
  torch.int64: "int64",
}

_PYTHON_TYPE_TO_DTYPE = {
  float: "float32",
  int: "int64",
  str: "int8",
}


def _validate_flow(flow: Union["Flow.Train", "Flow.Evaluate"]) -> None:
  if isinstance(flow, Flow.Evaluate):
    return
  if flow.optimizer is None and flow.local_epochs != 1:
    raise ValueError(
      "Flow.Train(optimizer=None) (FedSGD) requires local_epochs == 1; "
      f"gradient accumulation across epochs without an optimizer.step() is "
      f"meaningless (got local_epochs={flow.local_epochs})."
    )
  if flow.evaluate is not None:
    ev = flow.evaluate
    if not (0.0 < ev.dataset_frac < 1.0):
      raise ValueError(
        f"Flow.Train.Evaluate.dataset_frac must be in (0, 1); got {ev.dataset_frac}."
      )
    stage_int = int(ev.stage)
    if stage_int < 1 or stage_int > 7:
      raise ValueError(
        f"Flow.Train.Evaluate.stage must be a bitmask in 1..7; got {stage_int}."
      )


def _field_to_json(f) -> dict:
  ft = f.field_type
  if ft == torch.Tensor:
    dtype = "float32"
  elif ft in _PYTHON_TYPE_TO_DTYPE:
    dtype = _PYTHON_TYPE_TO_DTYPE[ft]
  elif hasattr(ft, 'dtype'):
    dtype = _DTYPE_MAP.get(ft.dtype, "float32")
  else:
    dtype = "float32"
  result = {"name": f.name, "dtype": dtype}
  if f.size:
    result["dims"] = [f.size]
  return result


class FederateConfig:
  """Training configuration for a federated task.

  ``federate()`` must be pure: the framework may invoke it more than once
  per iteration.
  """

  DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES = 4_000_000_000

  def __init__(
    self,
    flow: Union["Flow.Train", "Flow.Evaluate"],
    batch_size: int = 32,
    preprocess_cache: bool = False,
    preprocess_context_size_limit_bytes: int = DEFAULT_PREPROCESS_CONTEXT_SIZE_LIMIT_BYTES,
  ):
    if not isinstance(flow, (Flow.Train, Flow.Evaluate)):
      raise TypeError(
        f"FederateConfig.flow must be Flow.Train or Flow.Evaluate; got "
        f"{type(flow).__name__}."
      )
    _validate_flow(flow)
    self.flow = flow
    self.batch_size = batch_size
    self.preprocess_cache = preprocess_cache
    self.preprocess_context_size_limit_bytes = preprocess_context_size_limit_bytes

  def _to_json(
    self,
    datasets: dict = None,
    forward_params: list = None,
    loss_params: list = None,
  ) -> dict:
    flow_json = self.flow._to_json()
    result = {
      "flow": flow_json,
      "batch_size": self.batch_size,
    }
    if datasets is not None:
      result["datasets"] = datasets
    if forward_params is not None:
      result["forward_params"] = forward_params
    if loss_params is not None:
      result["loss_params"] = loss_params
    return result
