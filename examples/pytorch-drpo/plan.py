"""
DRPO — Direct Reward Policy Optimization (Federated PyTorch Example)
====================================================================
Two-agent DRPO over a synthetic 4-dim state, 2-action discrete
environment. Each agent generates its own rollout in `source()`.
Reward-weighted policy gradient and KL penalty against a FROZEN
reference policy — simpler than PPO (no clipped surrogate, no value
baseline) but with the "stay close to ref_model" regularization
characteristic of RLHF-style alignment.

Demonstrates:
- Reward-weighted policy gradient with KL regularization
- Frozen reference model (`ref_model = nn.Linear(...)`,
  `requires_grad_(False)`) — IFED auto-excludes the frozen submodule
  from the federated state, so agents only upload `policy.*` params
- Reference log-probs computed in `source()` under no_grad
- `prepare/finalize` thread `ref_params` through `InterState` so the
  server preserves the reference verbatim across rounds
- Synthetic rollout generated in `source()` — no physical dataset file
"""

import torch
import torch.nn as nn
from pathlib import Path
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
  """Carries frozen reference weights and round counter across iterations."""
  ref_params: Dict[str, torch.Tensor]
  round: int


# ---------------------------------------------------------------------------
# DRPO Model — one linear policy + one linear frozen reference
# ---------------------------------------------------------------------------

class DRPOModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=2),
      batch_size=32,
    )
    # KL-penalty coefficient (instance attribute -> module constant).
    self.kl_coeff: float = 0.01
    # Simple linear policy over 4-dim state, 2 discrete actions.
    self.policy = nn.Linear(4, 2)
    self.ref_model = nn.Linear(4, 2)
    self.ref_model.load_state_dict(self.policy.state_dict())
    for p in self.ref_model.parameters():
      p.requires_grad_(False)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars=sc, histograms=hist))

  def source(self) -> Dict[str, torch.Tensor]:
    # Synthetic environment: obs ~ N(0, I_4); reward +1 if action matches sign(sum(obs)).
    n = 128
    obs = torch.randn(n, 4)
    action = torch.randint(0, 2, (n,))
    want = (obs.sum(dim=-1) > 0).long()
    reward = torch.where(action == want, torch.tensor(1.0), torch.tensor(-1.0))
    # Frozen-reference log-probs under the pre-update reference policy.
    dev = self.ref_model.weight.device
    ref_logits = self.ref_model(obs.to(dev))
    ref_log_probs = torch.nn.functional.log_softmax(ref_logits, dim=-1)
    ref_log_prob = ref_log_probs.gather(1, action.long().unsqueeze(1).to(dev)).squeeze(1)
    return {
      "obs": obs,
      "action": action,
      "reward": reward,
      "ref_log_prob": ref_log_prob.cpu(),
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    """Policy logits over the 2 actions."""
    return self.policy(data['obs'])

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    """Reward-weighted gradient and KL penalty against ref_model."""
    # log pi_theta(a | s)
    log_probs = torch.nn.functional.log_softmax(output, dim=-1)
    log_prob = log_probs.gather(1, data['action'].long().unsqueeze(1)).squeeze(1)

    # Reward-weighted gradient (maximize expected reward -> minimize negative).
    reward_loss = -(log_prob * data['reward']).mean()

    # Forward KL approximation: E_theta[log pi_theta - log pi_ref].
    kl_penalty = (log_prob - data['ref_log_prob']).mean()

    return reward_loss + self.kl_coeff * kl_penalty


# ---------------------------------------------------------------------------
# Server callbacks — FedAvg over policy.* only; ref_model.* stays unchanged
# ---------------------------------------------------------------------------

def _split_params(params: Dict[str, torch.Tensor]) -> tuple[dict, dict]:
  """Partition a state_dict into (policy.*, ref_model.*)."""
  policy = {k: v for k, v in params.items() if k.startswith("policy.")}
  ref = {k: v for k, v in params.items() if k.startswith("ref_model.")}
  return policy, ref


def init(dir: Optional[Path]) -> ServerState:
  """Initial server state: policy and ref_model start from independent random weights."""
  return ServerState(model_params=dict(DRPOModel().state_dict()), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Send full state_dict to agents; stash ref weights in InterState."""
  _, ref_params = _split_params(server_state.model_params)
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(ref_params=ref_params, round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """FedAvg on policy weights only (frozen ref_model is excluded from the upload)."""
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics=MetricsBundle(scalars={}, histograms={}),
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Merge averaged policy weights with the unchanged ref_model weights."""
  merged: Dict[str, torch.Tensor] = {}
  merged.update(aggr_state.params)
  merged.update(inter_state.ref_params)
  return ServerState(
    model_params=merged,
    round=inter_state.round + 1,
  )


# ---------------------------------------------------------------------------
# Local eager test — `ifed task play .`
# ---------------------------------------------------------------------------

if __name__ == "__main__":
  from ifed_player import play

  play(__file__, agents=2)
