import torch
from dataclasses import dataclass
from typing import Dict, NamedTuple

from ifed import Dataset, Float, FederatedModel, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]


@dataclass
class Split:
  lo: torch.Tensor
  hi: torch.Tensor


class Samples(Dataset):
  value = Float()


class SplitModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=16)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self))

  def source(self, samples: Samples) -> Dict[str, torch.Tensor]:
    return samples.tensors()

  def split(self, x: torch.Tensor) -> Split:
    parts = (x[:, :1], x[:, 1:])
    return Split(*parts)

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    v = data['value'].unsqueeze(1)
    x = torch.cat([v, v * 2.0], dim=1)
    split = self.split(x)
    return split.hi - split.lo

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return output.sum()
