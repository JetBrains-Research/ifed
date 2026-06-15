import torch
import torch.nn as nn
from typing import Dict, NamedTuple

from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]


class Iris(Dataset):
  sepal_length = Float()
  sepal_width = Float()
  petal_length = Float()
  petal_width = Float()
  species = Integer()


class IrisModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
      batch_size=16,
    )
    torch.manual_seed(42)
    self.fc = nn.Linear(4, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self))

  def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
    return iris.tensors()

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.stack([data['sepal_length'], data['sepal_width'],
                     data['petal_length'], data['petal_width']], dim=1)
    return self.fc(x)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['species'].long())
