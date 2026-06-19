import torch
from typing import Dict, NamedTuple, Optional
from ifed import Dataset, Integer, Float, Boolean, String


class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]


class SampleDataset(Dataset):
  ii = Integer()
  ss = String()
  ff = Float()
  bb = Boolean()
