"""IFED PyTorch SDK — user-facing types for federated learning plans."""

from ifed import _torchscript

_torchscript.suppress_deprecations()

from ifed.types import (
  Dataset, _DatasetMeta,
  Integer, Float, Boolean, String, Categorical,
)
from ifed.errors import DriverError, TaskFailed
from ifed._failures import AgentExecutionError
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

from ifed.states import AgentState, AggrState, InterState, ServerState

from ifed.builder import (
  Evaluate, EvaluateFn, LossFn, LossValue, Mapper, Output, Reducer, Rows, Scores, Source,
  SourceFn, Target, build_collect, build_evaluate, build_train,
)
from ifed.builder.hooks import Loss
from ifed.builder.strategies import FedAvg, FedSgd, MetricAgg, Strategy
from ifed._params import dump_params, load_params
from ifed import cli


__all__ = [
  "AgentExecutionError",
  "cli",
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
