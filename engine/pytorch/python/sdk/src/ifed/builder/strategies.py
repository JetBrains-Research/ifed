"""``Strategy``: the four server phases, plus the ``FedAvg`` and ``FedSgd`` you get for free."""

import math
from pathlib import Path
from typing import Dict, List, Optional, Protocol, Tuple, TypeVar, runtime_checkable

import torch

from ifed.config import Optimizer
from ifed.metrics import MetricsBundle, aggregate_metrics, weighted_fedavg
from ifed.states import AggrState, AgentState, InterState, ServerState

S = TypeVar("S")
G = TypeVar("G")
I = TypeVar("I")


@runtime_checkable
class Strategy(Protocol[S, G, I]):
  """The four server phases ``build_train`` calls, as a shape rather than a base class.

  Nothing has to inherit it: a class of your own with these four methods is a strategy, and so
  are ``FedAvg`` and ``FedSgd``. Subclass one of those to change a single phase.

  Each state class is your own -- the executor reads it off the annotation, so the only rule is
  that it be a NamedTuple the codec can rebuild. ``S`` is what the round persists and
  ``task.result()`` hands back, ``G`` is what ``aggregate`` returns, and ``I`` is what
  ``prepare`` hands ``finalize`` past the agents. ``AgentState`` is the exception: it is what
  ``build_train``'s own ``load``/``dump`` put on the wire.

  A strategy may also carry ``optimizer``, ``local_epochs``, ``export`` and
  ``seed``; ``build_train`` reads each one if it is there and defaults it if not.
  """

  def init(self, input_dir: Optional[Path]) -> S: ...

  def prepare(self, server_state: S) -> Tuple[AgentState, I]: ...

  # the executor reads the agent-state class off this annotation, so an override has to keep it
  def aggregate(self, agent_states: List[AgentState]) -> G: ...

  def finalize(self, aggr_state: G, inter_state: I) -> S: ...


_WEIGHTED_FIX = (
  "Report the row count as the 'n' scalar from your own metrics, or pass "
  "strategy={strategy}(weighted=False) to weight every agent equally."
)


def _rows_reported(metrics: MetricsBundle) -> Optional[float]:
  """The row count an agent reported for the round as ``n``, or None if it reported none."""
  try:
    return float(metrics.overall("n"))
  except KeyError:
    return None


def _row_weights(agent_states: list, weighted: bool,
                 strategy: str) -> Tuple[list, List[float]]:
  """One rule for both paths: the agents with rows to average, and their weights."""
  fix = _WEIGHTED_FIX.format(strategy=strategy)
  rows = [_rows_reported(state.metrics) for state in agent_states]
  if weighted:
    missing = [i for i, n in enumerate(rows) if n is None]
    broken = {
      i: n for i, n in enumerate(rows)
      if n is not None and (n < 0.0 or not math.isfinite(n))
    }
    if missing or broken:
      raise ValueError(
        f"{strategy}(weighted=True) weights each agent by its 'n' scalar. Agents that reported "
        f"none: {missing}. Agents that reported one that is negative or not finite: {broken}. "
        f"{fix}"
      )
  # equal weights give a no-rows agent a real vote; a weight of 0.0 would cancel itself anyway.
  # No 'n' at all is unknown, not zero.
  kept = [
    (state, n if weighted else 1.0)
    for state, n in zip(agent_states, rows)
    if (1.0 if n is None else n) > 0.0
  ]
  if not kept:
    raise ValueError(
      f"{strategy}(weighted={weighted}) has no agent with rows to average: of the "
      f"{len(agent_states)} agents in this round none reported an 'n' above zero, so every "
      f"parameter would average to zero. {fix}"
    )
  return [state for state, _ in kept], [weight for _, weight in kept]


def _require_one_param_schema(param_dicts: list) -> None:
  """FedAvg averages by name, so a name or a shape one agent disagrees on corrupts the average."""
  none = [i for i, params in enumerate(param_dicts) if params is None]
  if none:
    raise ValueError(
      f"FedAvg averages the parameters each agent sends, and agents {none} of this round sent "
      f"none at all ('params=None' means 'send none', which is only legal server-to-agent for "
      f"round-one seeding). Replace the strategy with one that averages something else."
    )
  first = {key: (tuple(value.shape), value.dtype) for key, value in param_dicts[0].items()}
  for params in param_dicts[1:]:
    schema = {key: (tuple(value.shape), value.dtype) for key, value in params.items()}
    if set(schema) != set(first):
      raise ValueError(
        f"FedAvg got different parameter names from the agents of this round: one sent "
        f"{sorted(first)} and another sent {sorted(schema)}. Every agent has to send the same "
        f"names, so check that every agent runs the same net."
      )
    # a shape that merely broadcasts averages into a wrong-shaped model with no error at all
    broken = sorted(key for key in first if schema[key] != first[key])
    if broken:
      raise ValueError(
        f"FedAvg got different parameter shapes or dtypes from the agents of this round, under "
        f"{broken}: one sent {first[broken[0]]} and another sent {schema[broken[0]]}. Every agent "
        f"has to send the same shapes, so check that every agent runs the same net."
      )


def _require_finite(params: Dict[str, torch.Tensor]) -> None:
  """A nan or inf here is trained from next round and never recovers."""
  broken = sorted(key for key, value in params.items() if not bool(torch.isfinite(value).all()))
  if broken:
    raise ValueError(
      f"FedAvg averaged this round to non-finite parameters (nan or inf) under {broken}, which "
      f"the next round would train from. The local loss diverged: lower the learning rate, or "
      f"check the features for nan."
    )


_DEFAULT_OPTIMIZER = object()


class FedAvg:
  """Federated averaging as the four server phases ``build_train`` needs.

  Args:
    weighted: Weight each agent by the row count its metrics reported as ``n``
      (default), and fail on a round where any agent reports no ``n``. ``False`` gives
      every agent an equal weight and needs no ``n``, keeping an agent that reports none
      (its count is unknown, not zero). Either way an agent reporting ``n`` zero is dropped
      from the average, and a round where every agent reports zero fails instead of averaging.
    optimizer: The agents' local optimizer.
    local_epochs: Local training epochs per round.
  """

  def __init__(self, *, weighted: bool = True, optimizer: object = _DEFAULT_OPTIMIZER,
               local_epochs: int = 1):
    self.weighted = weighted
    # a fresh one per strategy: one shared instance would carry a tweak to lr into every other
    self.optimizer = Optimizer.Sgd() if optimizer is _DEFAULT_OPTIMIZER else optimizer
    self.local_epochs = local_epochs

  def init(self, input_dir: Optional[Path]) -> ServerState:
    return ServerState(
      params=None,
      round=0,
      metrics=MetricsBundle(scalars={}, histograms={}),
    )

  def prepare(self, server_state: ServerState) -> Tuple[AgentState, InterState]:
    return (
      AgentState(
        params=server_state.params,
        metrics=MetricsBundle(scalars={}, histograms={}),
      ),
      InterState(round=server_state.round),
    )

  def aggregate(self, agent_states: list[AgentState]) -> AggrState:
    bundle, _ = aggregate_metrics([state.metrics for state in agent_states])
    averaged, weights = _row_weights(agent_states, self.weighted, type(self).__name__)
    param_dicts = [state.params for state in averaged]
    _require_one_param_schema(param_dicts)
    params = weighted_fedavg(param_dicts, weights)
    _require_finite(params)
    return AggrState(params=params, metrics=bundle)

  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(
      params=aggr_state.params,
      round=inter_state.round + 1,
      metrics=aggr_state.metrics,
    )


class FedSgd(FedAvg):
  """One server-side SGD step per round, over the gradients the agents send.

  It sets ``optimizer=None``, which is FedSGD as everywhere else in the SDK: the agents run
  no optimizer and send raw gradients. The server owns the weights, so it needs the round-zero
  ones to start from and carries them past the agents in ``prepare``'s inter-state.

  Args:
    seed: The round-zero weights. ``build_train`` fills it with the trainable weights its
      ``net=`` bakes into the model, so pass one only to start somewhere else.
    lr: The server's step size over the averaged gradient.
    weighted: Weight each agent's gradient by the row count it reported as ``n``. Off by
      default, unlike ``FedAvg``: one gradient per agent is what a per-client privacy budget
      is spent on. Either way an agent reporting ``n`` zero is dropped.
  """

  def __init__(self, seed: Optional[Dict[str, torch.Tensor]] = None, *, lr: float = 0.5,
               weighted: bool = False):
    super().__init__(weighted=weighted, optimizer=None, local_epochs=1)
    self.seed = seed
    self.lr = lr

  def init(self, input_dir: Optional[Path]) -> ServerState:
    histograms: Dict[str, List[float]] = {}
    return ServerState(
      params=self.seed, round=0, metrics=MetricsBundle(scalars={}, histograms=histograms),
    )

  def prepare(self, server_state: ServerState) -> Tuple[AgentState, InterState]:
    histograms: Dict[str, List[float]] = {}
    return (
      AgentState(
        params=server_state.params,
        metrics=MetricsBundle(scalars={}, histograms=histograms),
      ),
      InterState(round=server_state.round, params=server_state.params),
    )

  def aggregate(self, agent_states: list[AgentState]) -> AggrState:
    bundle, _ = aggregate_metrics([state.metrics for state in agent_states])
    averaged, weights = _row_weights(agent_states, self.weighted, type(self).__name__)
    grad_dicts = [state.params for state in averaged]
    _require_one_param_schema(grad_dicts)
    grads = weighted_fedavg(grad_dicts, weights)
    _require_finite(grads)
    # AggrState.params is the wire slot; under FedSgd what travels in it is the averaged gradient
    return AggrState(params=grads, metrics=bundle)

  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    previous = inter_state.params
    if previous is None:
      raise ValueError(
        "FedSgd.finalize has no weights to step: prepare() carried none, which happens when "
        "init() returned params=None. build_train takes the round-zero weights off net=; a "
        "strategy driven by hand needs FedSgd(seed=MyNet().state_dict())."
      )
    gradients = aggr_state.params
    unknown = sorted(key for key in gradients if key not in previous)
    if unknown:
      raise ValueError(
        f"FedSgd steps the weights prepare() carried, and this round's agents sent gradients "
        f"under {unknown}, which no carried weight matches: the carried names are "
        f"{sorted(previous)}. Check that every agent runs the net the server seeded."
      )
    # a frozen weight gets no gradient, and stepping only the gradients would drop it each round
    stepped = {
      key: value - self.lr * gradients[key] if key in gradients else value
      for key, value in previous.items()
    }
    return ServerState(
      params=stepped, round=inter_state.round + 1, metrics=aggr_state.metrics,
    )
