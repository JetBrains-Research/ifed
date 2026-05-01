"""
Multi-File Plan — Federated PyTorch Plan
========================================
Same logic as `pytorch-generator`, split across three source files to
demonstrate that a plan can be modularized:

- `datasets.py` — `Dataset` subclasses (records and generators)
- `model.py`    — the `nn.Module` (forward / loss / federate config)
- `plan.py`     — this file: server callbacks (init / prepare / aggregate /
                  finalize) plus the `test()` smoke-test entry point

`plan.py` is the framework's entry point. The IFED loader places the plan
directory on `sys.path` at both compile time (`compile_plan.py`) and
agent runtime (`runner.py`), so `from datasets import ...` and
`from model import ...` resolve transparently.
"""

import torch
from dataclasses import dataclass, field as dc_field
from typing import NewType

from datasets import Synthetic
from model import BinaryClassifier

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


@dataclass
class ServerState:
  model_params: dict[str, torch.Tensor] = dc_field(default_factory=dict)
  round: int = 0


@dataclass
class InterState:
  round: int = 0


def init() -> ServerState:
  return ServerState(model_params=BinaryClassifier().state_dict(), round=0)


def prepare(server_state: ServerState):
  return dict(server_state.model_params), InterState(round=server_state.round)


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)


def test():
  from ifed import federate

  server_state = init()
  agent_state, inter_state = prepare(server_state)

  def run_agent(name: str) -> AgentState:
    builder = Synthetic()
    dataset = []
    while True:
      r = builder.make()
      if r is None:
        break
      dataset.append(r)
    print(f"{name}: generated {len(dataset)} synthetic records")
    result = federate(BinaryClassifier, agent_state, Synthetic=dataset)
    print(f"{name}: federate() => {list(result.keys())}")
    return AgentState(result)

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
