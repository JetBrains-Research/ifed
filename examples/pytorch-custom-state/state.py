import torch
import torch.nn as nn
from typing import Dict, List, NamedTuple, Optional

from ifed import FederatedModel, Flow, Optimizer, MetricsBundle, load_params, dump_params

class AgentState(NamedTuple):
  params: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle

class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: MetricsBundle

class ServerState(NamedTuple):
  model_params: Optional[Dict[str, torch.Tensor]]
  round: int

class InterState(NamedTuple):
  ref_params: Dict[str, torch.Tensor]
  round: int

class KTOModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=1e-3), local_epochs=2),
      batch_size=32,
    )
    torch.manual_seed(42)
    self.beta: float = 0.1

    self.policy_fc1 = nn.Linear(16, 16)
    self.policy_fc2 = nn.Linear(16, 1)

    self.ref_fc1 = nn.Linear(16, 16)
    self.ref_fc2 = nn.Linear(16, 1)
    for p in self.ref_fc1.parameters():
      p.requires_grad_(False)
    for p in self.ref_fc2.parameters():
      p.requires_grad_(False)

    # These parameters carry counts and coefficients between rounds.
    self.count_d = nn.Parameter(torch.tensor(0.0))
    self.count_u = nn.Parameter(torch.tensor(0.0))
    self.lambda_d = nn.Parameter(torch.tensor(1.0))
    self.lambda_u = nn.Parameter(torch.tensor(1.0))

  def load(self, state: AgentState) -> None:
    load_params(state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(), metrics=MetricsBundle(scalars=sc, histograms=hist))

  def _policy_score(self, prompt: torch.Tensor, completion: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, completion], dim=-1)
    h = torch.relu(self.policy_fc1(x))
    return self.policy_fc2(h).squeeze(-1)

  def _ref_score(self, prompt: torch.Tensor, completion: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, completion], dim=-1)
    h = torch.relu(self.ref_fc1(x))
    return self.ref_fc2(h).squeeze(-1)

  def source(self) -> Dict[str, torch.Tensor]:
    n = 200
    prompt = torch.randn(n, 8)
    desirable = (torch.rand(n) < 0.7)
    label = desirable.long()
    sign = torch.where(desirable, torch.tensor(1.0), torch.tensor(-1.0)).unsqueeze(-1)
    completion = sign * prompt + 0.1 * torch.randn(n, 8)

    label_f = label.float()
    self.count_d.add_(label_f.sum())
    self.count_u.add_((1.0 - label_f).sum())

    dev = self.policy_fc1.weight.device
    ref_logprob = self._ref_score(prompt.to(dev), completion.to(dev))

    return {
      "prompt": prompt,
      "completion": completion,
      "label": label,
      "ref_logprob": ref_logprob.cpu(),
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return self._policy_score(data['prompt'], data['completion'])

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    comp_rolled = torch.roll(data['completion'], shifts=1, dims=0)
    policy_rolled = self._policy_score(data['prompt'], comp_rolled)
    ref_rolled = self._ref_score(data['prompt'], comp_rolled)
    z_0 = torch.clamp(self.beta * (policy_rolled - ref_rolled).mean(), min=0.0).detach()

    r = self.beta * (output - data['ref_logprob'])

    label_f = data['label'].float()
    desirable_term = self.lambda_d.detach() * (1.0 - torch.sigmoid(r - z_0))
    undesirable_term = self.lambda_u.detach() * (1.0 - torch.sigmoid(z_0 - r))
    return (label_f * desirable_term + (1.0 - label_f) * undesirable_term).mean()

_REF_PREFIXES = ("ref_fc1.", "ref_fc2.")
_COUNT_KEYS = ("count_d", "count_u")

def init() -> ServerState:
  return ServerState(model_params=dict(KTOModel().state_dict()), round=0)

def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  params = dict(server_state.model_params)

  n_d = int(params["count_d"].item())
  n_u = int(params["count_u"].item())
  if n_d > 0 and n_u > 0:
    params["lambda_d"] = torch.tensor(1.0)
    params["lambda_u"] = torch.tensor(float(n_d) / float(n_u))

  # Count this round only; coefficients use the previous round’s totals.
  params["count_d"] = torch.tensor(0.0)
  params["count_u"] = torch.tensor(0.0)

  ref_params = {name: value for name, value in params.items()
                if name.startswith(_REF_PREFIXES)}
  return (
    AgentState(params=params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(ref_params=ref_params, round=server_state.round),
  )

def aggregate(agent_states: list[AgentState]) -> AggrState:
  result: Dict[str, torch.Tensor] = {}
  for key in agent_states[0].params:
    stacked = torch.stack([s.params[key] for s in agent_states])
    if key in _COUNT_KEYS:
      result[key] = stacked.sum(dim=0)
    else:
      result[key] = stacked.mean(dim=0)
  return AggrState(params=result, metrics=MetricsBundle(scalars={}, histograms={}))

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  merged: Dict[str, torch.Tensor] = {}
  merged.update(aggr_state.params)
  merged.update(inter_state.ref_params)
  return ServerState(
    model_params=merged,
    round=inter_state.round + 1,
  )
