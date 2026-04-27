"""
DRPO — Direct Reward Policy Optimization (Federated PyTorch Plan)
=================================================================
Reward-weighted policy gradient with a KL-divergence penalty against a
frozen reference policy. Simpler than PPO (no clipped surrogate, no
value baseline) but keeps the "stay close to ref_model" regularization
characteristic of RLHF-style alignment.

Reference-model pattern (same as DPO)
-------------------------------------
`self.policy` is trainable; `self.ref_model` is frozen via
`requires_grad_(False)`. The compiler adds `ref_model.` to
`exclude_param_prefixes` in config.json, so agents never send ref_model
weights back to the server. `InterState` carries the reference weights
across iterations so `finalize()` can re-attach them after FedAvg.

`preprocess_cache=True` is safe: the ref_model is truly frozen.
"""

import torch
import torch.nn as nn
import torch.nn.functional as F
from dataclasses import dataclass, field as dc_field
from typing import NewType

from ifed import Dataset, field, context, FederateConfig, Optimizer

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])


@dataclass
class ServerState:
  model_params: dict[str, torch.Tensor] = dc_field(default_factory=dict)
  round: int = 0


@dataclass
class InterState:
  """Carries frozen reference weights + round counter across iterations."""
  ref_params: dict[str, torch.Tensor] = dc_field(default_factory=dict)
  round: int = 0


# ---------------------------------------------------------------------------
# Dataset + context
# ---------------------------------------------------------------------------

class RLExperience(Dataset):
  state = field(float, size=4)
  action = field(int)
  reward = field(float)


@context
class DRPOContext:
  ref_log_prob: torch.Tensor


# ---------------------------------------------------------------------------
# DRPO Model — one linear policy + one linear frozen reference
# ---------------------------------------------------------------------------

class DRPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    # KL-penalty coefficient (instance attribute -> module constant).
    self.kl_coeff: float = 0.01
    # Simple linear policy over 4-dim state, 2 discrete actions.
    self.policy = nn.Linear(4, 2)
    self.ref_model = nn.Linear(4, 2)
    # Freeze the reference — detected by compile_plan and added to
    # exclude_param_prefixes.
    for p in self.ref_model.parameters():
      p.requires_grad_(False)

  def preprocess(self, data: RLExperience) -> DRPOContext:
    """Capture ref_model log-probs for the taken actions (no_grad)."""
    ref_logits = self.ref_model(data.state)
    ref_log_probs = F.log_softmax(ref_logits, dim=-1)
    ref_log_prob = ref_log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    return DRPOContext(ref_log_prob=ref_log_prob)

  def forward(self, data: RLExperience) -> torch.Tensor:
    """Policy logits over the 2 actions."""
    return self.policy(data.state)

  def loss(self, output: torch.Tensor, ctx: DRPOContext, data: RLExperience) -> torch.Tensor:
    """Reward-weighted gradient + KL penalty against ref_model."""
    # log pi_theta(a | s)
    log_probs = F.log_softmax(output, dim=-1)
    log_prob = log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)

    # Reward-weighted gradient (maximize expected reward -> minimize negative).
    reward_loss = -(log_prob * data.reward).mean()

    # Forward KL approximation: E_theta[log pi_theta - log pi_ref].
    kl_penalty = (log_prob - ctx.ref_log_prob).mean()

    return reward_loss + self.kl_coeff * kl_penalty

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Adam(lr=1e-4),
      local_epochs=2,
      batch_size=32,
      # ref_model is frozen across the whole task — safe to cache.
      preprocess_cache=True,
    )


# ---------------------------------------------------------------------------
# Server callbacks
# ---------------------------------------------------------------------------

def _split_params(params: dict[str, torch.Tensor]) -> tuple[dict, dict]:
  """Partition a state_dict into (policy.*, ref_model.*)."""
  policy = {k: v for k, v in params.items() if k.startswith("policy.")}
  ref = {k: v for k, v in params.items() if k.startswith("ref_model.")}
  return policy, ref


def init() -> ServerState:
  """Initial server state: policy and ref_model start from the same random weights."""
  model = DRPOModel()
  return ServerState(model_params=dict(model.state_dict()), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Send full state_dict to agents; stash ref weights in InterState."""
  _, ref_params = _split_params(server_state.model_params)
  return (
    AgentState(server_state.model_params),
    InterState(ref_params=ref_params, round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """FedAvg on policy weights only (ref_model was filtered by the agent)."""
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Merge averaged policy weights with the unchanged ref_model weights."""
  merged: dict[str, torch.Tensor] = {}
  merged.update(dict(aggr_state))
  merged.update(inter_state.ref_params)
  return ServerState(
    model_params=merged,
    round=inter_state.round + 1,
  )


# ---------------------------------------------------------------------------
# Test function
# ---------------------------------------------------------------------------

def test():
  """Smoke-test the DRPO plan end-to-end in eager mode."""
  from ifed import federate

  server_state = init()
  print(f"init() => round={server_state.round}, params={len(server_state.model_params)} tensors")

  agent_state, inter_state = prepare(server_state)
  print(f"prepare() => agent: {len(agent_state)} tensors, inter.ref: {len(inter_state.ref_params)} tensors")

  def run_agent(name: str) -> AgentState:
    n = 16
    dataset = []
    for _ in range(n):
      s = torch.randn(4)
      a = torch.randint(0, 2, (1,)).squeeze()
      r = torch.randn(1).squeeze()
      dataset.append(RLExperience.Record(state=s, action=a, reward=r))
    print(f"{name}: dataset = {n} experiences")
    full = federate(DRPOModel, agent_state, RLExperience=dataset)
    # Simulate the C++ save filter: drop ref_model.* from the contribution.
    policy_only = {k: v for k, v in full.items() if not k.startswith("ref_model.")}
    print(f"{name}: federate() => {len(policy_only)} policy tensors (ref_model filtered)")
    return AgentState(policy_only)

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => {len(aggr_state)} averaged tensors")
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}, total params={len(final_state.model_params)}")


if __name__ == "__main__":
  test()
