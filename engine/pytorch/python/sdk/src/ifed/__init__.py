"""IFED PyTorch SDK — user-facing types for federated learning plans."""

from ifed.types import (
  Dataset, _DatasetMeta, Field,
  _TypeDescriptor, Int, Float, Bool, String,
  FieldRef, StringFieldRef, StringColumn,
)
from ifed.config import (
  EvalStage, FederateConfig, Flow, Optimizer,
  _validate_flow, _field_to_json, _DTYPE_MAP, _PYTHON_TYPE_TO_DTYPE,
)

from typing import Dict
import torch
import torch.nn as nn


def load_params(model: nn.Module, params: Dict[str, torch.Tensor]) -> None:
  """strict=False tolerates name mismatches in either direction."""
  model.load_state_dict(params, strict=False)


def dump_params(model: nn.Module) -> Dict[str, torch.Tensor]:
  """Mode-locked: FedSGD ships gradients, all other flows ship weights."""
  flow = getattr(model, "_ifed_flow", None)
  if flow is None:
    flow = type(model).federate().flow
  if isinstance(flow, Flow.Train) and flow.optimizer is None:
    return {n: p.grad.detach().clone()
            for n, p in model.named_parameters() if p.grad is not None}
  return {n: p.detach().clone() for n, p in model.named_parameters()}


from ifed.runtime import (
  federate, _records_to_safetensors, _inspect_dataset_params,
  _get_preprocess_return_class, _validate_preprocess_return_class_eager,
  _validate_agent_state_class, _build_config_json,
)

__all__ = [
  "Dataset", "_DatasetMeta", "Field",
  "_TypeDescriptor", "Int", "Float", "Bool", "String",
  "FieldRef", "StringFieldRef", "StringColumn",
  "EvalStage", "FederateConfig", "Flow", "Optimizer",
  "load_params", "dump_params",
  "federate",
]
