from typing import Dict, NamedTuple, Optional
import torch

class AgentState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]

class ServerState(NamedTuple):
    params: Optional[Dict[str, torch.Tensor]]

class Weights(NamedTuple):
    scale: float
