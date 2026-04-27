"""
PPO — Proximal Policy Optimization (Federated PyTorch Plan)
===========================================================
Actor-critic policy gradient with a clipped surrogate objective.
Each agent refines the policy on locally-collected experiences, and
the server averages agents' weights via FedAvg each iteration.

Why PPO needs preprocess()
--------------------------
PPO's clipped objective requires the advantage A(s,a) computed from
the OLD policy value baseline — i.e., the model's weights BEFORE the
local-epoch gradient steps begin. `preprocess()` runs once per iteration
under no_grad, captures `(advantage, old_value)` with the pre-update
weights, and the 3-arg `loss(output, ctx, data)` consumes this context.

`preprocess_cache=False` because the baseline changes every iteration
(weights are updated by the server). Caching across iterations would
leak stale context.

Actor + critic in a single Tensor output
----------------------------------------
`forward()` returns a single tensor `[batch, 3]` that packs actor logits
(columns 0..1) and the critic value scalar (column 2). This avoids
NamedTuple returns, which require extra type plumbing in the TorchScript
wrapper. `loss()` unpacks via slicing.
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
  round: int = 0


# ---------------------------------------------------------------------------
# Dataset + context
# ---------------------------------------------------------------------------

class Experience(Dataset):
  state = field(float, size=4)
  action = field(int)
  reward = field(float)
  old_log_prob = field(float)


@context
class PPOContext:
  advantage: torch.Tensor
  old_value: torch.Tensor


# ---------------------------------------------------------------------------
# Model — single nn.Module, shared trunk + actor + critic heads
# ---------------------------------------------------------------------------

class PPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    # Clip and value-loss coefficients as instance attributes —
    # TorchScript tracks these as module constants.
    self.clip_eps: float = 0.2
    self.value_coef: float = 0.5
    self.shared = nn.Linear(4, 64)
    self.actor = nn.Linear(64, 2)
    self.critic = nn.Linear(64, 1)

  def forward(self, data: Experience) -> torch.Tensor:
    """Return a single [batch, 3] tensor: [action_logits (2) | value (1)]."""
    h = torch.relu(self.shared(data.state))
    logits = self.actor(h)              # [B, 2]
    value = self.critic(h)              # [B, 1]
    return torch.cat([logits, value], dim=-1)

  def preprocess(self, data: Experience) -> PPOContext:
    """Compute advantage & old-value from pre-update weights (no_grad)."""
    h = torch.relu(self.shared(data.state))
    old_value = self.critic(h).squeeze(-1)
    # Simplified advantage: reward minus value baseline (no GAE bootstrap).
    advantage = data.reward - old_value
    return PPOContext(advantage=advantage, old_value=old_value)

  def loss(self, output: torch.Tensor, ctx: PPOContext, data: Experience) -> torch.Tensor:
    # Unpack packed forward output.
    action_logits = output[:, :2]   # [B, 2]
    value = output[:, 2]            # [B]

    # Policy loss: clipped surrogate objective.
    # Note: torch.distributions is NOT TorchScript-compatible, so we use
    # log_softmax + gather to extract per-action log-probs.
    log_probs = F.log_softmax(action_logits, dim=-1)
    new_log_prob = log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)

    ratio = torch.exp(new_log_prob - data.old_log_prob)
    unclipped = ratio * ctx.advantage
    clipped = torch.clamp(ratio, 1.0 - self.clip_eps, 1.0 + self.clip_eps) * ctx.advantage
    policy_loss = -torch.min(unclipped, clipped).mean()

    # Value loss: regress critic toward observed reward.
    value_loss = F.mse_loss(value, data.reward)

    return policy_loss + self.value_coef * value_loss

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Adam(lr=3e-4),
      local_epochs=4,
      batch_size=64,
      # preprocess_cache=False because the value baseline depends on the
      # current weights, which change every iteration.
      preprocess_cache=False,
    )


# ---------------------------------------------------------------------------
# Server callbacks: init -> prepare -> [federate] -> aggregate -> finalize
# ---------------------------------------------------------------------------

def init() -> ServerState:
  model = PPOModel()
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  return (
    AgentState(server_state.model_params),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """FedAvg — mean-aggregate all parameters (policy + critic)."""
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=dict(aggr_state),
    round=inter_state.round + 1,
  )


# ---------------------------------------------------------------------------
# Test function — executed by `ifed test <task>` in eager mode
# ---------------------------------------------------------------------------

def test():
  """Smoke-test: init -> prepare -> federate -> aggregate -> finalize (eager)."""
  from ifed import federate

  server_state = init()
  print(f"init() => ServerState(round={server_state.round}, params={list(server_state.model_params.keys())})")

  agent_state, inter_state = prepare(server_state)

  def run_agent(name: str) -> AgentState:
    # Generate a tiny synthetic experience buffer (16 steps) for smoke testing.
    n = 16
    dataset = []
    for _ in range(n):
      s = torch.randn(4)
      a = torch.randint(0, 2, (1,)).squeeze()
      r = torch.randn(1).squeeze()
      # old_log_prob simulates the policy that collected this experience.
      # In a real rollout it'd be logged during env interaction.
      olp = torch.randn(1).squeeze() * 0.5 - 0.7  # roughly log(0.5)
      dataset.append(Experience.Record(state=s, action=a, reward=r, old_log_prob=olp))
    print(f"{name}: dataset = {n} experiences")
    result = federate(PPOModel, agent_state, Experience=dataset)
    print(f"{name}: federate() => {list(result.keys())}")
    return result

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => {list(aggr_state.keys())}")
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => ServerState(round={final_state.round})")


if __name__ == "__main__":
  test()
