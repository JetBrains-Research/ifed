"""IFED PyTorch SDK — user-facing types for federated learning plans."""

from ifed._types import Dataset, _DatasetMeta, Field, State, field, state
from ifed._config import (
  EvalStage, FederateConfig, Flow, Optimizer,
  _validate_flow, _field_to_json, _DTYPE_MAP, _PYTHON_TYPE_TO_DTYPE,
)

from typing import Any, Dict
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


def federate(model_class: type, agent_state: Any, **datasets: list) -> Any:
  """Run one round of federated computation.

  When ifed_compiler + ifed_server + ifed_agent are installed, runs the
  honest production pipeline (compile → server phases → C++ training).
  Falls back to the pure-Python eager implementation otherwise.
  """
  # TODO: when honest pipeline is wired, try ifed_compiler + ifed_server +
  # ifed_agent first and only fall back to eager if agent-runtime native
  # bindings are unavailable.
  from ifed._eager import federate_eager
  return federate_eager(model_class, agent_state, **datasets)


__all__ = [
  "Dataset", "_DatasetMeta", "Field", "State", "field", "state",
  "EvalStage", "FederateConfig", "Flow", "Optimizer",
  "load_params", "dump_params", "federate",
]
