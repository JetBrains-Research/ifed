"""
Multi-File Plan — Federated PyTorch Plan
========================================
Same logic as `pytorch-generator`, split across three source files to
demonstrate that a plan can be modularized:

- `datasets.py` — `Dataset` subclasses (records and generators)
- `model.py`    — the `nn.Module` (forward / loss / federate config) plus
                  `AgentState` NamedTuple shape
- `plan.py`     — this file: server callbacks (init / prepare / aggregate /
                  finalize) plus the `test()` smoke-test entry point

`plan.py` is the framework's entry point. IFED places the plan directory
on `sys.path` for both the build step and agent execution, so
`from datasets import ...` and `from model import ...` resolve
transparently from any module within the plan.
"""

import torch
from typing import Dict, NamedTuple

from datasets import Synthetic
from model import AgentState, BinaryClassifier


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int


class InterState(NamedTuple):
  round: int


def init(model: BinaryClassifier) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


def test():
  from ifed_player import play

  play(__file__, agents=2)


if __name__ == "__main__":
  test()
