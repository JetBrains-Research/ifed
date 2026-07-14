"""Default server callbacks for interactive tasks.

Used when the caller doesn't supply their own ``init`` / ``prepare`` /
``aggregate`` / ``finalize``: broadcast the round input's params, sum the
gradients agents return (FedSGD dump), finalize to the summed result.

Everything in this module is cloudpickled **by value** into the server plan
(see ``_bundle.build_server_plan``): the executor's venv has ifed-sdk but not
ifed-client, so nothing here may be pickled by reference.
"""

import warnings
from typing import Dict, List, NamedTuple, Optional, Tuple

import torch

from ifed.metrics import MetricsBundle


class AgentState(NamedTuple):
  """Field-compatible with the state a FunctionalModel plan dumps/loads."""
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


class ModelState(NamedTuple):
  """Default FunctionalModel server state: parameters to broadcast to agents."""
  params: Optional[Dict[str, torch.Tensor]]


def RoundInput(*args, **kwargs) -> ModelState:
  """Deprecated adapter for :class:`ModelState`."""
  warnings.warn(
    "RoundInput is deprecated; use ModelState for FunctionalModel server state",
    DeprecationWarning,
    stacklevel=2,
  )
  return ModelState(*args, **kwargs)


class RoundMarker(NamedTuple):
  """Placeholder inter state (nothing carries from prepare to finalize)."""
  round: int


class RoundResult(NamedTuple):
  """Default round result: gradient sums across agents + contributor count."""
  grads: Dict[str, torch.Tensor]
  count: int


def make_default_callbacks(params_template: Dict[str, torch.Tensor]) -> dict:
  def init(seed_dir) -> ModelState:
    return ModelState(params=params_template)

  def prepare(state: ModelState) -> Tuple[AgentState, RoundMarker]:
    # Non-empty placeholder metrics: the agent-bound state is torch-pickled
    # and torch cannot type empty containers.
    metrics = MetricsBundle(scalars={"_": 0.0}, histograms={"_": [0.0]})
    return AgentState(params=state.params, metrics=metrics), RoundMarker(round=0)

  def aggregate(states: List[AgentState]) -> RoundResult:
    if not states:
      raise ValueError("aggregate received no agent states")
    grads: Dict[str, torch.Tensor] = {}
    for state in states:
      if state.params is None:
        raise ValueError("agent state has no params")
      for key, value in state.params.items():
        grads[key] = grads[key] + value if key in grads else value.clone()
    return RoundResult(grads=grads, count=len(states))

  def finalize(aggr: RoundResult, marker: RoundMarker) -> RoundResult:
    return aggr

  return {"init": init, "prepare": prepare, "aggregate": aggregate, "finalize": finalize}
