"""IFED PyTorch SDK — user-facing types for federated learning plans."""

from ifed.types import (
  Dataset, _DatasetMeta,
  Integer, Float, Boolean, String, Categorical,
)
from ifed.errors import DriverError, TaskFailed
from ifed.agent_schema import AgentSchema
from ifed.tokenizer import Tokenizer
from ifed.config import (
  EvalContext, EvalStage, FederateConfig, FederatedModel, Flow, Optimizer, TrainEvaluate,
)

from ifed.metrics import (
  Metrics, BinaryMetrics, MulticlassMetrics, RegressionMetrics, MetricsBundle,
  aggregate_metrics, classification_metrics, multiclass_metrics, regression_metrics,
  weighted_fedavg,
)
from ifed.task import (
  BuiltInDataset, FederatedDataset, FederatedDatastore, LocalDatastore, ParquetDataset, Plan,
  session, submit,
)

from typing import Dict, Optional
import torch
import torch.nn as nn


_TRANSFERRED_BY_AGENT = (
  "the agent transfers parameters itself; the compiler points this call at the "
  "bridge op, so it is not callable from plain Python"
)


def load_params(params: Optional[Dict[str, torch.Tensor]]) -> None:
  """Copy server-sent parameters into the model. Use inside ``load()``::

    def load(self, state: AgentState) -> None:
      load_params(state.params)

  ``None`` leaves the model's own initialized weights untouched (iteration-1 seeding).
  """
  raise NotImplementedError(f"load_params: {_TRANSFERRED_BY_AGENT}")


def dump_params() -> Dict[str, torch.Tensor]:
  """Return the trainable parameters to send back. Use inside ``dump()``::

    def dump(self) -> AgentState:
      return AgentState(params=dump_params())

  Frozen parameters are excluded. With FedSGD (``optimizer=None``) these are gradients.
  """
  raise NotImplementedError(f"dump_params: {_TRANSFERRED_BY_AGENT}")


def _register_param_ops() -> None:
  """Bind the two stubs to the bridge ops so TorchScript compiles them directly."""
  try:
    from torch.jit._builtins import _register_builtin
  except ImportError as e:
    raise ImportError(
      f"torch {torch.__version__} has no 'torch.jit._builtins._register_builtin'. It is a "
      f"private torch API that IFED depends on: without it load_params() and dump_params() "
      f"fail deep inside TorchScript compilation. Lower the torch pin in 'ifed-sdk' to a "
      f"version that still has it, or update the SDK to one that supports this torch."
    ) from e

  _register_builtin(load_params, "ifed::load_params")
  _register_builtin(dump_params, "ifed::dump_params")


_register_param_ops()


from ifed.states import AgentState, AggrState, InterState, ServerState

# last: hooks.py reads load_params/dump_params off this module while it is still being built
from ifed.builder import (
  Evaluate, EvaluateFn, LossFn, LossValue, Mapper, Output, Reducer, Rows, Scores, Source,
  SourceFn, Target, build_collect, build_evaluate, build_train,
)
from ifed.builder.hooks import Loss
from ifed.builder.strategies import FedAvg, FedSgd, MetricAgg, Strategy


__all__ = [
  "Dataset", "_DatasetMeta",
  "Integer", "Float", "Boolean", "String", "Categorical",
  "Tokenizer",
  "EvalContext", "EvalStage", "FederateConfig", "FederatedModel", "Flow", "Optimizer", "TrainEvaluate",
  "load_params", "dump_params",
  "Metrics", "BinaryMetrics", "MulticlassMetrics", "RegressionMetrics", "MetricsBundle",
  "aggregate_metrics", "classification_metrics", "multiclass_metrics", "regression_metrics",
  "weighted_fedavg",
  "DriverError", "TaskFailed",
  "BuiltInDataset", "FederatedDataset", "FederatedDatastore", "LocalDatastore",
  "ParquetDataset", "Plan",
  "session", "submit",
  "AgentState", "AggrState", "Evaluate", "InterState", "ServerState",
  "FedAvg", "FedSgd", "MetricAgg", "Loss", "Strategy",
  "Source", "Mapper", "Reducer", "build_collect", "build_evaluate", "build_train",
  "SourceFn", "LossFn", "EvaluateFn", "Rows", "Scores", "Output", "Target", "LossValue",
]
