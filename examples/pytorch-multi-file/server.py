"""
Multi-File Plan — Federated PyTorch Plan
========================================
A synthetic-data plan split across source files to demonstrate that a
plan can be modularized:

- `datasets.py`  — `Dataset` subclasses (none here: `source()` generates data)
- `model.py`     — the `FederatedModel` (source / forward / loss) plus
                   `AgentState` NamedTuple shape
- `callbacks.py` — this file: server callbacks (init / prepare / aggregate /
                   finalize) plus the `__main__` play-mode runner

There is no required `plan.py`. IFED loads and merges every `.py` in the
plan and puts the plan directory on `sys.path` for both the build step
and agent execution, so `from datasets import ...` and
`from model import ...` resolve transparently from any module.
"""

import torch
from pathlib import Path
from typing import Dict, NamedTuple, Optional

from ifed import MetricsBundle
from model import AgentState, BinaryClassifier


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle


class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int


class InterState(NamedTuple):
  round: int


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics=MetricsBundle(scalars={}, histograms={}),
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


if __name__ == "__main__":
  from ifed.player import play

  play(__file__, agents=2)
