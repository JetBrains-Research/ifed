from dataclasses import dataclass
from enum import IntFlag
import math
from typing import NamedTuple, Optional, Union
from weakref import WeakKeyDictionary


class EvalContext(NamedTuple):
  stage: int
  epoch: int = -1
  # Derived flags: TorchScript resolves NamedTuple fields but not enum members,
  # so scripted code tests these instead of comparing stage to EvalStage.
  is_before_train: bool = False
  is_after_epoch: bool = False
  is_after_train: bool = False


class EvalStage(IntFlag):
  """Bitmask controlling when evaluation runs during training.

  Combine stages with ``|``: ``EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN``
  """
  NONE = 0
  """No stage prefix. Use for metrics tracked outside ``evaluate()``."""
  BEFORE_TRAIN = 1
  """Run evaluation before the first training epoch."""
  AFTER_EPOCH = 2
  """Run evaluation after every training epoch."""
  AFTER_TRAIN = 4
  """Run evaluation after the last training epoch."""


class _OptimizerBase:
  _type = ""
  def _to_json(self) -> dict: raise NotImplementedError


class _Sgd(_OptimizerBase):
  """Stochastic Gradient Descent optimizer.

  Args:
    lr: Learning rate (default 0.01).
    momentum: Momentum factor (default 0.0). Note: optimizer state (momentum buffer)
      is not persisted across federated rounds — it resets each round.
    weight_decay: L2 regularization coefficient (default 0.0).
  """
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
  """Adam optimizer (adaptive learning rate with momentum).

  Args:
    lr: Learning rate (default 0.001).
    beta1: Exponential decay rate for the first moment (default 0.9).
    beta2: Exponential decay rate for the second moment (default 0.999).
    weight_decay: L2 regularization coefficient (default 0.0).

  Note: optimizer state (running mean/variance) is not persisted across
  federated rounds — it resets each round. Adam still helps local convergence
  within a single round's local epochs.
  """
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
  """AdamW optimizer (Adam with decoupled weight decay).

  Args:
    lr: Learning rate (default 0.001).
    beta1: Exponential decay rate for the first moment (default 0.9).
    beta2: Exponential decay rate for the second moment (default 0.999).
    weight_decay: Weight decay coefficient (default 0.01).
  """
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
  """Available optimizers for local training.

  Usage::

    Optimizer.Sgd(lr=0.01, momentum=0.9)
    Optimizer.Adam(lr=0.001)
    Optimizer.AdamW(lr=0.001, weight_decay=0.01)
  """
  Sgd = _Sgd
  Adam = _Adam
  AdamW = _AdamW


@dataclass
class TrainEvaluate:
  """Evaluation configuration for training flow.

  Controls when and how the model is evaluated during training.

  Args:
    stage: When to evaluate — a bitmask of ``EvalStage`` values.
      Example: ``EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN``
    dataset_frac: Fraction of data reserved for evaluation (0 < frac < 1).
      The remaining ``1 - dataset_frac`` is used for training.
  """
  stage: "EvalStage"
  dataset_frac: float


class Flow:
  """Training or evaluation flow for a federated model.

  Usage::

    Flow.Train(optimizer=Optimizer.Adam(lr=0.001))
    Flow.Train(optimizer=Optimizer.Sgd(), local_epochs=3)
    Flow.Evaluate()
  """
  @dataclass
  class Train:
    """Training flow — each agent trains the model on its local data.

    Args:
      optimizer: Local optimizer. ``None`` means FedSGD (send raw gradients,
        no local optimizer step). Note: optimizer state resets each round.
      local_epochs: Number of local training epochs per round (default 1); must be >= 1.
        With ``optimizer=None`` (FedSGD), must be 1.
      shuffle: Shuffle training data each epoch (default True).
      evaluate: Optional evaluation during training. See ``TrainEvaluate``.
    """
    optimizer: Optional[_OptimizerBase] = None
    local_epochs: int = 1
    shuffle: bool = True
    evaluate: Optional["TrainEvaluate"] = None

    def _to_json(self) -> dict:
      result = {
        "kind": "train",
        "optimizer": self.optimizer._to_json() if self.optimizer is not None else None,
        "local_epochs": self.local_epochs,
        "shuffle": self.shuffle,
      }
      if self.evaluate is not None:
        result["evaluate"] = {
          "stage": int(self.evaluate.stage),
          "dataset_frac": float(self.evaluate.dataset_frac),
        }
      return result

  @dataclass
  class Evaluate:
    """Evaluation-only flow — no training, just run the evaluate() method."""
    def _to_json(self) -> dict:
      return {"kind": "evaluate"}

  @dataclass
  class Collect:
    """Collection flow — run source() and dump() only, no training or evaluation."""
    def _to_json(self) -> dict:
      return {"kind": "collect"}


def _finite_number(value) -> bool:
  if isinstance(value, bool) or not isinstance(value, (int, float)):
    return False
  try:
    return math.isfinite(value)
  except OverflowError:
    return False


def _validate_optimizer(optimizer) -> None:
  if optimizer is None:
    return
  if not isinstance(optimizer, _OptimizerBase):
    raise TypeError(f"Flow.Train.optimizer must be an Optimizer instance or None; got {optimizer!r}.")
  config = optimizer._to_json()
  for name, value in [("lr", config["lr"]), *config["params"].items()]:
    is_beta = name in ("beta1", "beta2")
    if not _finite_number(value) or value < 0 or (is_beta and value >= 1):
      bounds = "in [0, 1)" if is_beta else ">= 0"
      raise ValueError(f"Flow.Train.optimizer.{name} must be a finite number {bounds}; got {value!r}.")


def _validate_batch_size(batch_size) -> None:
  if batch_size is not None and (isinstance(batch_size, bool)
                                 or not isinstance(batch_size, int) or batch_size < 1):
    raise TypeError(f"batch_size must be a positive int or None for one full batch; got {batch_size!r}.")


def _validate_flow(flow: Union["Flow.Train", "Flow.Evaluate", "Flow.Collect"]) -> None:
  if isinstance(flow, (Flow.Evaluate, Flow.Collect)):
    return
  if not isinstance(flow, Flow.Train):
    raise TypeError(f"flow must be Flow.Train, Flow.Evaluate, or Flow.Collect; got {flow!r}.")
  epochs = flow.local_epochs
  if isinstance(epochs, bool) or not isinstance(epochs, int) or epochs < 1:
    raise ValueError(
      f"Flow.Train.local_epochs must be an int >= 1; got {epochs!r}."
    )
  if not isinstance(flow.shuffle, bool):
    raise TypeError(f"Flow.Train.shuffle must be True or False; got {flow.shuffle!r}.")
  _validate_optimizer(flow.optimizer)
  if flow.optimizer is None and flow.local_epochs != 1:
    raise ValueError(
      "Flow.Train(optimizer=None) (FedSGD) requires local_epochs == 1; "
      f"gradient accumulation across epochs without an optimizer.step() is "
      f"meaningless (got local_epochs={flow.local_epochs})."
    )
  if flow.evaluate is not None:
    ev = flow.evaluate
    if not isinstance(ev, TrainEvaluate):
      raise TypeError(f"Flow.Train.evaluate must be TrainEvaluate or None; got {ev!r}.")
    if not _finite_number(ev.dataset_frac) or not (0.0 < ev.dataset_frac < 1.0):
      raise ValueError(
        f"TrainEvaluate.dataset_frac (Evaluate.holdout) must be a finite number in (0, 1); got {ev.dataset_frac!r}."
      )
    if isinstance(ev.stage, bool) or not isinstance(ev.stage, int):
      raise TypeError(f"TrainEvaluate.stage (Evaluate.at) must be an EvalStage bitmask; got {ev.stage!r}.")
    if ev.stage < 1 or ev.stage > 7:
      raise ValueError(
        f"TrainEvaluate.stage (Evaluate.at) must be a bitmask in 1..7; got {ev.stage!r}."
      )


class FederateConfig:
  """Internal config object — prefer using ``FederatedModel`` directly."""
  def __init__(
    self,
    flow: Union["Flow.Train", "Flow.Evaluate", "Flow.Collect"],
    batch_size: Optional[int] = None,
  ):
    _validate_flow(flow)
    _validate_batch_size(batch_size)
    self.flow = flow
    self.batch_size = batch_size

  def _to_json(self) -> dict:
    _validate_flow(self.flow)
    _validate_batch_size(self.batch_size)
    return {
      "flow": self.flow._to_json(),
      "batch_size": self.batch_size if self.batch_size is not None else -1,
    }


import torch.nn as nn

_federated_configs: WeakKeyDictionary[type, FederateConfig] = WeakKeyDictionary()

class FederatedModel(nn.Module):
  """Base class for federated learning models.

  Subclass this instead of ``nn.Module``. Declare the training flow and
  batch size in the constructor::

    class MyModel(FederatedModel):
      def __init__(self):
        super().__init__(
          flow=Flow.Train(optimizer=Optimizer.Adam(lr=0.001)),
          batch_size=64,
        )
        self.fc = nn.Linear(10, 1)

  Required methods to implement:
    - ``source(self, data: MyDataset) -> Dict[str, Tensor]`` — transform raw data to training tensors
    - ``forward(self, data: Dict[str, Tensor]) -> Tensor`` — required for training and evaluation
    - ``loss(self, output: Tensor, data: Dict[str, Tensor]) -> Tensor`` — required for training
    - ``evaluate(self, output, data, ctx: EvalContext) -> None`` — required when evaluation is configured
    - ``load(self, state: AgentState) -> None`` — load state from server
    - ``dump(self) -> AgentState`` — dump state to send back to server

  Args:
    flow: Training or evaluation flow (``Flow.Train(...)``, ``Flow.Evaluate()``, or ``Flow.Collect()``).
    batch_size: Number of samples per batch. None = full dataset in one batch.
  """
  def __init__(
    self,
    flow: Union["Flow.Train", "Flow.Evaluate", "Flow.Collect"],
    batch_size: Optional[int] = None,
  ):
    super().__init__()
    _federated_configs[type(self)] = FederateConfig(flow=flow, batch_size=batch_size)
