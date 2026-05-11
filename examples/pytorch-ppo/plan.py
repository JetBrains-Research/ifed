"""
PPO — Proximal Policy Optimization (Federated PyTorch Example)
==============================================================
Two-agent PPO over a synthetic 4-dim state, 2-action discrete environment.
Each agent generates experiences on-the-fly via the `make()`
generator (no physical dataset file needed).

Demonstrates:
- RL-style plan with `preprocess(...) -> Ctx` + 3-arg `loss()`
- Generator dataset (`Experience.make`) for procedural experience synthesis
- FedAvg over all policy + critic params
- Full init -> prepare -> federate -> aggregate -> finalize cycle
"""

import torch
import torch.nn as nn
from dataclasses import dataclass
from typing import Dict, NamedTuple, Optional

from ifed import Dataset, field, state, FederateConfig, Flow, Optimizer, load_params, dump_params


class AgentState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class AggrState(NamedTuple):
  params: Dict[str, torch.Tensor]
  metrics: Dict[str, float]


class ServerState(NamedTuple):
  model_params: Dict[str, torch.Tensor]
  round: int


class InterState(NamedTuple):
  round: int


# ---------------------------------------------------------------------------
# Dataset + context
# ---------------------------------------------------------------------------

class Experience(Dataset):
  # We use `obs` rather than `state` for the observation field because
  # `state(...)` is also the name of ifed's generator-state descriptor
  # (used below for `counter`). A class-body binding named `state` would
  # shadow it during class definition.
  obs = field(float, size=4)
  action = field(int)
  reward = field(float)
  old_log_prob = field(float)

  # Generator state — `counter` persists across make() calls and stops
  # the stream at 64 records per agent.
  counter = state(int)

  def make(self) -> "Optional[Experience.Record]":
    if self.counter >= 64:
      return None
    self.counter += 1
    # Synthetic environment:
    # - obs ~ N(0, I_4)
    # - action: random {0, 1}
    # - reward: +1 if action matches sign(sum(obs)), else -1
    #   -> the optimal policy can be learned from correlating sign of
    #      sum(obs) with action.
    s = torch.randn(4)
    a = torch.randint(0, 2, (1,)).squeeze()
    want = (s.sum() > 0).long()
    r = torch.where(a == want, torch.tensor(1.0), torch.tensor(-1.0))
    # old_log_prob: behavior policy is uniform over 2 actions -> log(0.5) ≈ -0.693
    olp = torch.tensor(-0.6931)
    return Experience.Record(obs=s, action=a, reward=r, old_log_prob=olp)


@dataclass
class PPOContext:
  advantage: torch.Tensor
  old_value: torch.Tensor


# ---------------------------------------------------------------------------
# PPO Model — packed tensor output (actor logits + critic value)
# ---------------------------------------------------------------------------

class PPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    # TorchScript-friendly: instance attributes act as module constants.
    self.clip_eps: float = 0.2
    self.value_coef: float = 0.5
    self.shared = nn.Linear(4, 32)
    self.actor = nn.Linear(32, 2)
    self.critic = nn.Linear(32, 1)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def preprocess(self, data: Experience) -> PPOContext:
    """Compute advantage + old_value under pre-update weights (no_grad)."""
    h = torch.relu(self.shared(data.obs))
    old_value = self.critic(h).squeeze(-1)
    advantage = data.reward - old_value
    return PPOContext(advantage=advantage, old_value=old_value)

  def forward(self, data: Experience) -> torch.Tensor:
    """Return [batch, 3] tensor: columns 0..1 = action logits, column 2 = value."""
    h = torch.relu(self.shared(data.obs))
    return torch.cat([self.actor(h), self.critic(h)], dim=-1)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, ctx: PPOContext, data: Experience) -> torch.Tensor:
    action_logits = output[:, :2]
    value = output[:, 2]

    # Clipped surrogate objective (torch.distributions not TorchScript-able).
    log_probs = torch.nn.functional.log_softmax(action_logits, dim=-1)
    new_log_prob = log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    ratio = torch.exp(new_log_prob - data.old_log_prob)
    unclipped = ratio * ctx.advantage
    clipped = torch.clamp(ratio, 1.0 - self.clip_eps, 1.0 + self.clip_eps) * ctx.advantage
    policy_loss = -torch.min(unclipped, clipped).mean()

    # Value regression loss.
    value_loss = torch.nn.functional.mse_loss(value, data.reward)

    return policy_loss + self.value_coef * value_loss

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=3),
      batch_size=16,
      # preprocess_cache=False: value baseline depends on current weights.
      preprocess_cache=False,
    )


# ---------------------------------------------------------------------------
# Server callbacks — standard FedAvg
# ---------------------------------------------------------------------------

def init(model: PPOModel) -> ServerState:
  return ServerState(model_params=model.state_dict(), round=0)


def prepare(server_state: ServerState):
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(
    model_params=aggr_state.params,
    round=inter_state.round + 1,
  )


# ---------------------------------------------------------------------------
# Local eager test — `ifed task test .`
# ---------------------------------------------------------------------------

def test():
  from ifed import federate

  model = PPOModel()
  server_state = init(model)
  print(f"init() => round={server_state.round}")

  agent_state, inter_state = prepare(server_state)

  def run_agent(name: str) -> AgentState:
    # Simulate the generator: produce records until make() returns None.
    builder = Experience()
    dataset = []
    while True:
      r = builder.make()
      if r is None:
        break
      dataset.append(r)
    print(f"{name}: generated {len(dataset)} experiences")
    result = federate(PPOModel, agent_state, Experience=dataset)
    print(f"{name}: federate() => {len(result.params)} tensors")
    return result

  s1 = run_agent("agent 1")
  s2 = run_agent("agent 2")
  aggr = aggregate([s1, s2])
  final_state = finalize(aggr, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
