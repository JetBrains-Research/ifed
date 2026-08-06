"""
PPO with Auxiliary Baseline — Multi-Source source() Example
===========================================================
Two-agent PPO that demonstrates how `source()` can synthesize and combine
MULTIPLE signals in a single pass. A trajectory rollout is paired
row-by-row with a precomputed value baseline — and BOTH are folded into
the per-record tensors used by `loss()`.

Why split a baseline out of the trajectory?
-------------------------------------------
In real RL pipelines the value baseline is often produced by a separate
critic network, a moving-average target, or even a simulation oracle.
Decoupling it from the trajectory rollout lets you regenerate or backfill
the baseline independently of the rollouts.

What this plan demonstrates:
- `source()` synthesizes both the trajectory rollout and the auxiliary value
  baseline, then derives the advantage from the two — all returned as a
  single Dict[str, Tensor] consumed batch-by-batch by forward()/loss().
- `forward()` and `loss()` consume the trajectory observations/actions;
  the advantage and old_value are extra keys produced by source().
- No physical files are needed — source() takes no dataset parameter and
  synthesizes everything.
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
  round: int


# ---------------------------------------------------------------------------
# PPO Model — source() builds trajectory + baseline, forward+loss only one
# ---------------------------------------------------------------------------

class PPOModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=3),
      batch_size=16,
    )
    self.clip_eps: float = 0.2
    self.value_coef: float = 0.5
    self.shared = nn.Linear(4, 32)
    self.actor = nn.Linear(32, 2)
    self.critic = nn.Linear(32, 1)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars=sc, histograms=hist))

  def source(self) -> Dict[str, torch.Tensor]:
    n = 128
    obs = torch.randn(n, 4)
    action = torch.randint(0, 2, (n,))
    want = (obs.sum(dim=-1) > 0).long()
    reward = torch.where(action == want, torch.tensor(1.0), torch.tensor(-1.0))
    old_log_prob = torch.full((n,), -0.6931)
    state_value = torch.randn(n) * 0.1
    advantage = reward - state_value
    return {
      "obs": obs,
      "action": action,
      "reward": reward,
      "old_log_prob": old_log_prob,
      "advantage": advantage,
      "old_value": state_value,
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    """Return [batch, 3] tensor: columns 0..1 = action logits, column 2 = value."""
    h = torch.relu(self.shared(data['obs']))
    return torch.cat([self.actor(h), self.critic(h)], dim=-1)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    action_logits = output[:, :2]
    value = output[:, 2]

    log_probs = torch.nn.functional.log_softmax(action_logits, dim=-1)
    new_log_prob = log_probs.gather(1, data['action'].long().unsqueeze(1)).squeeze(1)
    ratio = torch.exp(new_log_prob - data['old_log_prob'])
    unclipped = ratio * data['advantage']
    clipped = torch.clamp(ratio, 1.0 - self.clip_eps, 1.0 + self.clip_eps) * data['advantage']
    policy_loss = -torch.min(unclipped, clipped).mean()

    value_loss = torch.nn.functional.mse_loss(value, data['reward'])

    return policy_loss + self.value_coef * value_loss


# ---------------------------------------------------------------------------
# Server callbacks — standard FedAvg (same as the single-dataset PPO example)
# ---------------------------------------------------------------------------

def init(dir: Optional[Path]) -> ServerState:
  return ServerState(model_params=None, round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics=MetricsBundle(scalars={}, histograms={}),
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


# ---------------------------------------------------------------------------
# Local eager test — `ifed task play .`
# ---------------------------------------------------------------------------

if __name__ == "__main__":
  from ifed_player import play

  play(__file__, agents=2)
