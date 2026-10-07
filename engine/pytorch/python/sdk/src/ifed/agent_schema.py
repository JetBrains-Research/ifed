"""The declared structure and contribution constraints of an agent's output state."""

import inspect
from dataclasses import dataclass, field
from typing import Dict, Optional, Tuple, Union, get_args, get_type_hints

import torch


@dataclass(frozen=True)
class _InvalidAgentState:
  reason: str


def _skip_invalid_agent_states(callback):
  callback._ifed_skip_invalid_agent_states = True
  return callback


@dataclass(frozen=True)
class AgentSchema:
  """Unknown parameter constraints are None; an empty mapping expects no parameters."""

  state_type: type
  params: Optional[Dict[str, Tuple[Tuple[int, ...], torch.dtype]]] = None
  metrics: Dict[str, Union[str, Tuple[float, ...], None]] = field(default_factory=dict)

  def __post_init__(self):
    object.__setattr__(self, "params", None if self.params is None else dict(self.params))
    object.__setattr__(self, "metrics", dict(self.metrics))


def _resolve_agent_schema(model, aggregate, supplied=None):
  bound = getattr(aggregate, "_ifed_agent_schema", None)
  if supplied is not None and bound is not None and supplied != bound:
    raise ValueError("aggregate() is already bound to a different AgentSchema")
  schema = bound if bound is not None else supplied
  dump = getattr(model, "dump", None)
  output = get_type_hints(dump).get("return") if dump is not None else None
  parameters = list(inspect.signature(aggregate).parameters)
  annotation = get_type_hints(aggregate).get(parameters[0]) if parameters else None
  args = get_args(annotation)
  received = args[0] if args else None
  declared = [kind for kind in (output, received, schema.state_type if schema else None) if kind is not None]
  if declared and any(kind != declared[0] for kind in declared[1:]):
    raise ValueError("Agent state types disagree: dump() return type, aggregate() input type, "
                     "and AgentSchema.state_type must match")
  return schema if schema is not None else AgentSchema(declared[0]) if declared else None


def _bind_agent_schema(callback, schema):
  if schema is None or getattr(callback, "_ifed_agent_schema", None) is schema:
    return callback
  try:
    inspect.signature(callback).bind([], agent_schema=schema)
    accepts_schema = True
  except TypeError:
    accepts_schema = False

  def aggregate(agent_states):
    if accepts_schema:
      return callback(agent_states, agent_schema=schema)
    return callback(agent_states)

  aggregate.__annotations__["agent_states"] = list[schema.state_type]
  aggregate.__signature__ = inspect.signature(aggregate)
  aggregate.__wrapped__ = callback
  aggregate._ifed_agent_schema = schema
  aggregate._ifed_skip_invalid_agent_states = getattr(callback, "_ifed_skip_invalid_agent_states", False)
  return aggregate


def _parameter_problem(params, expected):
  if expected is None:
    return None
  if set(params or {}) != set(expected):
    return "reported parameter names different from the plan"
  for name, (shape, dtype) in expected.items():
    value = params[name]
    if tuple(value.shape) != shape or value.dtype != dtype:
      return f"reported parameter '{name[:80]}' shape or dtype different from the plan"
  return None
