"""Half the parameters are frozen; the agent must send only the trainable ones."""

import json
import os
from pathlib import Path
from typing import Dict, NamedTuple, Optional

import torch
import torch.nn as nn

from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params


class Xs(Dataset):
  x = Float()
  y = Integer()


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class ServerState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class Model(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=4)
    self.trainable = nn.Linear(1, 2)
    self.frozen = nn.Linear(1, 2)
    for p in self.frozen.parameters():
      p.requires_grad_(False)

  def load(self, state: AgentState) -> None:
    load_params(state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params())

  def source(self, data: Xs) -> Dict[str, torch.Tensor]:
    return data.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.trainable(data['x'].unsqueeze(1)) + self.frozen(data['x'].unsqueeze(1))

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['y'].long())


def init(dir: Optional[Path]) -> ServerState:
  return ServerState(params=None)


def prepare(server_state: ServerState):
  return AgentState(params=server_state.params), ServerState(params=None)


def aggregate(agent_states: list[AgentState]) -> AgentState:
  return agent_states[0]


def finalize(aggr_state: AgentState, inter_state: ServerState) -> ServerState:
  out = os.environ.get("IFED_FROZEN_TEST_OUT")
  if out:
    Path(out).write_text(json.dumps(sorted(aggr_state.params.keys())))
  return ServerState(params=aggr_state.params)
