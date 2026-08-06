"""
Model for the multi-file plan.

Defines the `FederatedModel` (source / forward / loss) plus the
`AgentState` shape. Splitting the model into its own file works because
the IFED PyTorch loader merges every `.py` in the plan and puts the plan
directory on `sys.path` at both compile time and runtime.
"""

import torch
import torch.nn as nn
from typing import Dict, List, NamedTuple, Optional

from ifed import FederatedModel, Flow, Optimizer, MetricsBundle, load_params, dump_params


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle


class BinaryClassifier(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01), local_epochs=1),
      batch_size=16,
    )
    self.fc1 = nn.Linear(4, 8)
    self.fc2 = nn.Linear(8, 2)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars=sc, histograms=hist))

  def source(self) -> Dict[str, torch.Tensor]:
    n = 128
    x = torch.randn(n, 4)
    label = (x.sum(dim=1) > 0).long()
    return {"x": x, "label": label}

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    x = torch.relu(self.fc1(data['x']))
    return self.fc2(x)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, data['label'].long())
