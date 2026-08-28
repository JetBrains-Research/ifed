"""The states the server phases pass around, and the one an agent sends back."""

from typing import Dict, NamedTuple, Optional

import torch

from ifed.metrics import MetricsBundle


class AgentState(NamedTuple):
  """What one agent sends back at the end of a round.

  Args:
    params: Trained parameters with the ``net.`` prefix stripped; ``None`` sends none.
    metrics: Scalars and histograms the server aggregates, including the ``n_sum`` row
      count ``FedAvg(weighted=True)`` weights by.
  """
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


class AggrState(NamedTuple):
  """What ``aggregate`` produced from one round's agents.

  Args:
    params: The averaged parameters, under the same names the agents sent.
    metrics: The agents' metrics reduced to one bundle.
  """
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle


class ServerState(NamedTuple):
  """The server's own state, carried from one round to the next.

  Args:
    params: Parameters the next round trains from; ``None`` lets the agents keep the
      weights they initialized themselves (iteration-1 seeding).
    round: Rounds completed so far.
    metrics: The metrics of the round that produced this state.
  """
  params: Optional[Dict[str, torch.Tensor]]
  round: int
  metrics: MetricsBundle


class InterState(NamedTuple):
  """What ``prepare`` hands its own ``finalize``, past the agents.

  Args:
    round: The round number ``prepare`` ran for.
    params: The server weights sent to the agents this round, for a ``finalize`` that needs
      what they stepped from. ``FedSgd`` fills it; ``FedAvg`` leaves it ``None``.
  """
  round: int
  params: Optional[Dict[str, torch.Tensor]] = None
