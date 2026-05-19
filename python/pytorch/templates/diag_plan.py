"""Minimal diagnostic plan for PyTorch engine smoke test."""

import torch
import torch.nn as nn
from typing import Dict, NamedTuple

from ifed import Dataset, field, FederateConfig, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class Diag(Dataset):
  x = field(int)
  y = field(float)


class DiagModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.w = nn.Parameter(torch.ones(1))
    self.b = nn.Parameter(torch.zeros(1))

  def forward(self, data: Diag) -> torch.Tensor:
    return data.x.float() * self.w + self.b

  def loss(self, output: torch.Tensor, data: Diag) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output, data.y)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
      batch_size=2,
    )


def test():
  from ifed_player import play_agent

  state = AgentState(params=dict(DiagModel().state_dict()), metrics={})
  data = [Diag.Record(x=torch.randint(0, 10, (1,)).squeeze(), y=torch.randn(1).squeeze()) for _ in range(20)]
  result = play_agent(__file__, state, ("Diag", data))
  print(f"params: {list(result.params.keys())}")


if __name__ == "__main__":
  test()
