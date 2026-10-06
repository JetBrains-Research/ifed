"""``Strategy``: the four server phases, plus the ``FedAvg`` and ``FedSgd`` you get for free."""

import numbers
from typing import Dict, List, Optional, Protocol, Tuple, TypeVar, runtime_checkable

import torch

from ifed.config import Optimizer
from ifed.agent_schema import (AgentSchema, _InvalidAgentState, _parameter_problem,
                              _skip_invalid_agent_states)
from ifed.metrics import (MetricsBundle, _average_parameters, _metric_contributors,
                          _reduce_metrics, _report_skips, _usable_results)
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

  A strategy may also carry ``optimizer``, ``local_epochs`` and ``seed``; ``build_train``
  reads each one if it is there and defaults it if not.

  An aggregate callback requires ``agent_schema`` as a keyword argument.
  The builder supplies the plan's declared agent-state structure, parameters, and metrics.
  Overrides can forward it to ``super().aggregate()`` to use the built-in validation.
  """

  def init(self) -> S: ...

  def prepare(self, server_state: S) -> Tuple[AgentState, I]: ...

  # the executor reads the agent-state class off this annotation, so an override has to keep it
  def aggregate(self, agent_states: List[AgentState], *, agent_schema: AgentSchema) -> G: ...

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


def _check_max_skipped(value: float) -> float:
  """How much of a round may be skipped before it fails: the same bound for every strategy."""
  # bool is a Real in range, and True would silently mean skip the whole round
  if isinstance(value, bool) or not isinstance(value, numbers.Real) or not 0.0 <= value <= 1.0:
    raise ValueError(f"max_skipped is a share of the round, so it is 0.0 to 1.0, not "
                     f"{value}.")
  return value


def _row_weights(agent_states: list, weighted: bool,
                 strategy: str) -> Tuple[List[int], List[float], Dict[int, str]]:
  """One rule for both paths: the agents with rows to average, and their weights."""
  fix = _WEIGHTED_FIX.format(strategy=strategy)
  kept: list = []
  skipped: Dict[int, str] = {}
  for i, state in enumerate(agent_states):
    n = _rows_reported(state.metrics)
    if n is None:
      # no 'n' at all is unknown, not zero, so equal weights still give the agent a real vote
      if weighted:
        skipped[i] = "reported none"
      else:
        kept.append((i, 1.0))
    elif n == 0.0:
      # a weight of 0.0 would cancel itself anyway
      skipped[i] = "reported no rows"
    else:
      kept.append((i, n if weighted else 1.0))

  if not kept:
    raise ValueError(
      f"{strategy}(weighted={weighted}) has no agent with rows to average: of the "
      f"{len(agent_states)} agents in this round none is usable, as {skipped}, so every "
      f"parameter would average to zero. {fix}"
    )
  return [i for i, _ in kept], [weight for _, weight in kept], skipped


def _poolable(agent_states: list, strategy: str, agent_schema: AgentSchema):
  live, reasons = [], {}
  for i, state in enumerate(agent_states):
    if isinstance(state, _InvalidAgentState):
      reasons[i] = state.reason
      continue
    problem = _parameter_problem(state.params, agent_schema.params)
    if problem:
      reasons[i] = problem
    else:
      live.append(i)
  if not live and reasons:
    _report_skips(strategy, len(agent_states), live, reasons)
  kept, why = _metric_contributors(
    [agent_states[i].metrics for i in live], strategy,
    agent_schema.metrics,
  )
  reasons.update({live[i]: reason for i, reason in why.items()})
  return [live[i] for i in kept], reasons


def _contributors(agent_states: list, weighted: bool, strategy: str,
                  max_skipped: float, agent_schema: AgentSchema) -> Tuple[list, List[float]]:
  live, reasons = _poolable(agent_states, strategy, agent_schema)

  kept, weights, why = _row_weights([agent_states[i] for i in live], weighted, strategy)
  reasons.update({live[i]: reason for i, reason in why.items()})
  live = [live[i] for i in kept]

  kept, why, _ = _usable_results([agent_states[i].params for i in live], weights)
  reasons.update({live[i]: reason for i, reason in why.items()})
  live = [live[i] for i in kept]

  _report_skips(strategy, len(agent_states), live, reasons, max_skipped, stacklevel=4)
  return [agent_states[i] for i in live], [weights[i] for i in kept]


_DEFAULT_OPTIMIZER = object()


class FedAvg:
  """Federated averaging as the four server phases ``build_train`` needs.

  An agent result the round cannot use is skipped with a warning rather than failing the
  round: no params at all or an empty params dict, a nan or inf in parameters or metric values,
  a parameter schema or metric keys the majority disagrees with, invalid or mismatched
  histogram boundaries, undeclared metric names or invalid metadata references,
  a row count it cannot weight by, or a row or metric weight a millionfold over the
  round's own median. Equally large metric schema groups pool compatible shared metrics
  and warn about omitted keys without skipping their agents. Skipping is all or nothing -- a
  skipped agent's metrics stay out of the round's bundle too, so the reported ``n`` counts
  the rows that shaped the model. Past ``max_skipped`` of the round, and on a round where
  nothing is usable, it fails instead.

  Args:
    weighted: Weight each agent by the row count its metrics reported as ``n``
      (default), skipping an agent that reports none, or reports one that is negative or
      not finite. ``False`` gives every agent an equal weight and needs no ``n``, keeping an
      agent that reports none (its count is unknown, not zero). Either way an agent reporting
      ``n`` zero is skipped, and a round with no usable agent fails instead of averaging.
    max_skipped: How much of a round may be skipped before the round fails, as a share of the
      agents in it (default half). ``0.0`` fails on the first unusable agent, ``1.0`` averages
      whatever is left. Skipping keeps one bad agent from failing a round; this keeps a round
      that is mostly bad from passing as an average of it.
    optimizer: The agents' local optimizer.
    local_epochs: Local training epochs per round.
  """

  def __init__(self, *, weighted: bool = True, max_skipped: float = 0.5,
               optimizer: object = _DEFAULT_OPTIMIZER, local_epochs: int = 1):
    self.weighted = weighted
    self.max_skipped = _check_max_skipped(max_skipped)
    # a fresh one per strategy: one shared instance would carry a tweak to lr into every other
    self.optimizer = Optimizer.Sgd() if optimizer is _DEFAULT_OPTIMIZER else optimizer
    self.local_epochs = local_epochs

  def init(self) -> ServerState:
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

  @_skip_invalid_agent_states
  def aggregate(self, agent_states: list[AgentState], *, agent_schema: AgentSchema) -> AggrState:
    contributors, weights = _contributors(
      agent_states, self.weighted, type(self).__name__, self.max_skipped, agent_schema)
    bundle, _ = _reduce_metrics([state.metrics for state in contributors])
    params = _average_parameters([state.params for state in contributors], weights)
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
  no optimizer. Builder plans send the mean gradient over each agent's training rows.
  The server owns the weights, so it needs the round-zero
  ones to start from and carries them past the agents in ``prepare``'s inter-state.

  Args:
    seed: The round-zero weights. ``build_train`` fills it with the trainable weights its
      ``net=`` bakes into the model, so pass one only to start somewhere else.
    lr: The server's step size over the averaged gradient.
    weighted: Weight each agent's gradient by the row count it reported as ``n``; builder
      plans count trained rows after preprocessing and holdout. Off by
      default, unlike ``FedAvg``: one gradient per agent is what a per-client privacy budget
      is spent on. Either way an agent reporting ``n`` zero is skipped.
    max_skipped: How much of a round may be skipped before the round fails, as a share of the
      agents in it (default half). See ``FedAvg``.
  """

  def __init__(self, seed: Optional[Dict[str, torch.Tensor]] = None, *, lr: float = 0.5,
               weighted: bool = False, max_skipped: float = 0.5):
    super().__init__(weighted=weighted, max_skipped=max_skipped, optimizer=None, local_epochs=1)
    self.seed = seed
    self.lr = lr

  def init(self) -> ServerState:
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


class MetricAgg:
  """Aggregate the agents' metrics and leave the model alone: the four phases of a measuring round.

  Nothing but metrics travels. ``prepare`` sends no parameters, so every agent measures the
  weights the plan baked into the model, and ``finalize`` carries none forward either -- the
  model a round starts from is the model it ends with. It is what ``build_evaluate`` defaults
  to, and ``FedAvg`` is not: averaging needs parameters to average, and an evaluate-only round
  sends none -- ``prepare`` carries none out and the agent dumps an empty params dict.

  An agent whose metrics the round cannot pool is skipped with a warning rather than failing
  the round: a non-finite scalar metric or histogram count; a negative or non-finite avg weight
  or row count ``n``; or a set of metric keys the majority of the round disagrees with. An agent
  that reports no rows is pooled, not skipped -- an empty shard is a measurement, and nothing
  here weights by the count. Past ``max_skipped`` of the round, and on a round where nothing
  is poolable, it fails instead.

  Args:
    max_skipped: How much of a round may be skipped before the round fails, as a share of the
      agents in it (default half). ``0.0`` fails on the first unusable agent, ``1.0`` pools
      whatever is left. Skipping keeps one bad agent from failing a round; this keeps a round
      that is mostly bad from passing as a measurement of it.
  """

  optimizer = None
  local_epochs = 1

  def __init__(self, *, max_skipped: float = 0.5):
    self.max_skipped = _check_max_skipped(max_skipped)

  def init(self) -> ServerState:
    return ServerState(
      params=None,
      round=0,
      metrics=MetricsBundle(scalars={}, histograms={}),
    )

  def prepare(self, server_state: ServerState) -> Tuple[AgentState, InterState]:
    return (
      AgentState(
        params=None,
        metrics=MetricsBundle(scalars={}, histograms={}),
      ),
      InterState(round=server_state.round),
    )

  @_skip_invalid_agent_states
  def aggregate(self, agent_states: list[AgentState], *, agent_schema: AgentSchema) -> AggrState:
    name = type(self).__name__
    kept, skipped = _poolable(agent_states, name, agent_schema)
    _report_skips(name, len(agent_states), kept, skipped, self.max_skipped, stacklevel=3)
    bundle, _ = _reduce_metrics([agent_states[i].metrics for i in kept])
    return AggrState(params=None, metrics=bundle)

  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(
      params=None,
      round=inter_state.round + 1,
      metrics=aggr_state.metrics,
    )
