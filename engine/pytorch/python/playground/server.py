import torch
from pathlib import Path
from typing import Optional
from data import AgentState
from agent import TriggerModel


def init(dir: Optional[Path]):
  return AgentState(params=None)


def prepare(server_state: AgentState):
  return server_state, server_state


def aggregate(agent_states: list[AgentState]) -> AgentState:
  return AgentState(
    params={
      k: torch.stack([s.params[k] for s in agent_states]).mean(dim=0)
      for k in agent_states[0].params
    },
  )


def finalize(aggr_state: AgentState, _: AgentState) -> AgentState:
  return aggr_state
