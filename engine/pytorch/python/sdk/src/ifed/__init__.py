"""IFED PyTorch SDK for authoring, compiling, and executing federated tasks."""

from ifed.types import (
  Dataset, _DatasetMeta,
  Integer, Float, Boolean, String, Categorical,
)
from ifed.tokenizer import Tokenizer
from ifed.config import (
  EvalContext, EvalStage, FederateConfig, FederatedModel, Flow, Optimizer, TrainEvaluate,
)

from ifed.metrics import (
  Metrics, BinaryMetrics, MulticlassMetrics, RegressionMetrics, MetricsBundle,
  aggregate_metrics, classification_metrics, multiclass_metrics, regression_metrics,
  weighted_fedavg,
)

from ifed.functional import FunctionalModel
from ifed import pytorch
from ifed._defaults import ModelState
from ifed._http import DriverError
from ifed.errors import (
  ConfigurationError,
  IdleDeadlineExceededError,
  ReporterUnavailableError,
  RoundInProgressError,
  RoundResultExpiredError,
)
from ifed.client import Client, Execution, IterationTimeoutError, RoundHandle, Run
from ifed.simulation import (
  AgentGroup,
  InlineRecords,
  LocalData,
  Simulation,
  SimulationDataset,
  UrlData,
)
from ifed.task import (
  AssignSeparationPolicy,
  ComputationPolicy,
  DataAvailability,
  Population,
  Requirements,
  Task,
)

from typing import Dict, Optional
import torch
import torch.nn as nn


def load_params(model: nn.Module, params: Optional[Dict[str, torch.Tensor]]) -> None:
  """Load model parameters from a state dict. Use inside ``load()``::

    def load(self, state: AgentState) -> None:
      load_params(self, state.params)

  ``None`` leaves the model's own initialized weights untouched (iteration-1 seeding).
  """
  if params is not None:
    model.load_state_dict(params, strict=False)


def dump_params(model: nn.Module) -> Dict[str, torch.Tensor]:
  """Dump model parameters as a state dict. Use inside ``dump()``::

    def dump(self) -> AgentState:
      return AgentState(params=dump_params(self))

  With FedSGD (``optimizer=None``), returns gradients instead of weights.
  """
  from ifed.config import _federated_configs
  config = _federated_configs.get(type(model))
  flow = config.flow if config is not None else None
  if isinstance(flow, Flow.Train) and flow.optimizer is None:
    return {n: p.grad.detach().clone()
            for n, p in model.named_parameters() if p.grad is not None}
  return {n: p.detach().clone() for n, p in model.named_parameters()}


__all__ = [
  "Dataset", "_DatasetMeta",
  "Integer", "Float", "Boolean", "String", "Categorical",
  "Tokenizer",
  "EvalContext", "EvalStage", "FederateConfig", "FederatedModel", "Flow", "Optimizer", "TrainEvaluate",
  "FunctionalModel",
  "pytorch",
  "Client", "Task", "Population", "ComputationPolicy", "AssignSeparationPolicy",
  "Requirements", "DataAvailability", "Execution", "Run", "RoundHandle",
  "Simulation", "AgentGroup", "SimulationDataset", "InlineRecords", "LocalData", "UrlData",
  "DriverError", "IterationTimeoutError", "ConfigurationError", "RoundInProgressError",
  "RoundResultExpiredError", "IdleDeadlineExceededError", "ReporterUnavailableError",
  "ModelState",
  "load_params", "dump_params",
  "Metrics", "BinaryMetrics", "MulticlassMetrics", "RegressionMetrics", "MetricsBundle",
  "aggregate_metrics", "classification_metrics", "multiclass_metrics", "regression_metrics",
  "weighted_fedavg",
]
