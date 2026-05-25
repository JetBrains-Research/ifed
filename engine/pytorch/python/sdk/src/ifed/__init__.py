"""IFED PyTorch SDK — user-facing types for federated learning plans."""

from ifed.types import (
  Dataset, StringColumn, _DatasetMeta,
  FloatColumn, IntegerColumn, BooleanColumn, CategoricalColumn,
  FloatColumns, IntegerColumns, BooleanColumns, CategoricalColumns,
  Integer, Float, Boolean, String, Categorical,
)
from ifed.config import (
  EvalContext, EvalStage, FederateConfig, FederatedModel, Flow, Optimizer, TrainEvaluate,
)

from ifed.metrics import (
  Metrics, BinaryMetrics, MulticlassMetrics, RegressionMetrics,
  aggregate_metrics, derive_classification, derive_multiclass, derive_regression,
  weighted_fedavg,
)

from typing import Dict
import torch
import torch.nn as nn


def load_params(model: nn.Module, params: Dict[str, torch.Tensor]) -> None:
  """Load model parameters from a state dict. Use inside ``load()``::

    def load(self, state: AgentState) -> None:
      load_params(self, state.params)
  """
  model.load_state_dict(params, strict=False)


def dump_params(model: nn.Module) -> Dict[str, torch.Tensor]:
  """Dump model parameters as a state dict. Use inside ``dump()``::

    def dump(self) -> AgentState:
      return AgentState(params=dump_params(self))

  With FedSGD (``optimizer=None``), returns gradients instead of weights.
  """
  from ifed.config import _federated_configs
  config = _federated_configs.get(type(model))
  if config is not None:
    flow = config.flow
  elif hasattr(type(model), 'federate'):
    flow = type(model).federate().flow
  else:
    flow = None
  if isinstance(flow, Flow.Train) and flow.optimizer is None:
    return {n: p.grad.detach().clone()
            for n, p in model.named_parameters() if p.grad is not None}
  return {n: p.detach().clone() for n, p in model.named_parameters()}


__all__ = [
  "Dataset", "StringColumn", "_DatasetMeta",
  "FloatColumn", "IntegerColumn", "BooleanColumn", "CategoricalColumn",
  "FloatColumns", "IntegerColumns", "BooleanColumns", "CategoricalColumns",
  "Integer", "Float", "Boolean", "String", "Categorical",
  "EvalContext", "EvalStage", "FederateConfig", "FederatedModel", "Flow", "Optimizer", "TrainEvaluate",
  "load_params", "dump_params",
  "Metrics", "BinaryMetrics", "MulticlassMetrics", "RegressionMetrics",
  "aggregate_metrics", "derive_classification", "derive_multiclass", "derive_regression",
  "weighted_fedavg",
]
