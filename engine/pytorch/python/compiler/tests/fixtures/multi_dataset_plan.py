import torch
import torch.nn as nn
from typing import Dict, NamedTuple

from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]


class Iris(Dataset):
  sepal_length = Float()
  species = Integer()


class Counts(Dataset):
  count = Integer()


# Declared as (Iris, Counts) so signature order differs from sorted order.
class MultiInputModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)),
      batch_size=16,
    )
    torch.manual_seed(42)
    self.fc = nn.Linear(1, 3)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self))

  def source(self, iris: Iris, counts: Counts) -> Dict[str, torch.Tensor]:
    return {
      "features": iris.sepal_length.tensor().unsqueeze(1),
      "label": iris.species.tensor(),
      "weight": counts.count.tensor().float(),
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self.fc(data['features'])

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    ce = torch.nn.functional.cross_entropy(output, data['label'].long(), reduction='none')
    return (ce * data['weight']).mean()
