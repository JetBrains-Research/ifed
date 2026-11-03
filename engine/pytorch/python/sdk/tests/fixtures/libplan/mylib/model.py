from typing import Dict, List, NamedTuple, Optional, Tuple
import torch, torch.nn as nn
from ifed import Dataset, FederatedModel, Float, Flow, Optimizer, dump_params, load_params
from mylib.shapes import AgentState, ServerState, Weights  # package-relative sibling
from otherlib import Knob

class Xs(Dataset):
    x = Float()
    y = Float()

class LocalKnob(NamedTuple):
    scale: float

class Tiny(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.Adam(lr=0.01)), batch_size=1)
        self.fc = nn.Linear(1, 1)

    def source(self, data: Xs) -> Dict[str, torch.Tensor]:
        return data.tensors()

    def rescale(self, data: Xs, k: Knob) -> torch.Tensor:
        return data.tensors()["x"] * k.scale

    def rescale_optional(self, data: Xs, k: Optional[LocalKnob]) -> torch.Tensor:
        values = data.tensors()["x"]
        return values if k is None else values * k.scale

    def nested_knobs(self, data: Xs, knobs: Dict[str, List[Tuple[LocalKnob, Knob]]]) -> Tuple[LocalKnob, Knob]:
        return knobs["pair"][0]

    def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return self.fc(data["x"].unsqueeze(1)).squeeze(-1)

    def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
        return torch.nn.functional.mse_loss(output, data["y"])

    def load(self, state: AgentState) -> None:
        load_params(state.params)

    def dump(self) -> AgentState:
        return AgentState(params=dump_params())

def init() -> ServerState:
    return ServerState(params=None)

def prepare(server_state: ServerState):
    return AgentState(params=server_state.params), ServerState(params=server_state.params)

def aggregate(states: list[AgentState]) -> AgentState:
    return states[0]

def finalize(aggr: AgentState, inter: ServerState) -> ServerState:
    return ServerState(params=aggr.params)
