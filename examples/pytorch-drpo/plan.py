"""
DRPO — Direct Reward Policy Optimization (Federated PyTorch Example)
====================================================================
Two-agent DRPO over a synthetic 4-dim state, 2-action discrete
environment. Each agent generates its own rollout via the `make()`
generator. Reward-weighted policy gradient and KL penalty against a
FROZEN reference policy — simpler than PPO (no clipped surrogate, no
value baseline) but with the "stay close to ref_model" regularization
characteristic of RLHF-style alignment.

Demonstrates:
- Reward-weighted policy gradient with KL regularization
- Frozen reference model (`ref_model = nn.Linear(...)`,
  `requires_grad_(False)`) — IFED auto-excludes the frozen submodule
  from the federated state, so agents only upload `policy.*` params
- `preprocess_cache=True` — ref weights are constant for the lifetime of
  the task, so per-record `ref_log_prob` is cached on the agent disk
- `prepare/finalize` thread `ref_params` through `InterState` so the
  server preserves the reference verbatim across rounds
- Generator dataset with `(state, action, reward)` records — no physical
  dataset file needed

TorchScript / generator naming note:
- The field is renamed `obs` (rather than `state`) because this example
  uses a generator with `state(int)` — a class-body binding named `state`
  would shadow that descriptor at class definition time. PPO does the
  same renaming for the same reason.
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
  """Carries frozen reference weights and round counter across iterations."""
  ref_params: Dict[str, torch.Tensor]
  round: int


# ---------------------------------------------------------------------------
# Dataset + context
# ---------------------------------------------------------------------------

class RLExperience(Dataset):
  # `obs` rather than `state` because `state(...)` from ifed is used
  # below for the generator counter. A class-body binding named `state`
  # would shadow that descriptor.
  obs = field(float, size=4)
  action = field(int)
  reward = field(float)

  # Generator state — `counter` persists across make() calls and stops
  # the stream at 200 records per agent.
  counter = state(int)

  def make(self) -> "Optional[RLExperience.Record]":
    if self.counter >= 200:
      return None
    self.counter += 1
    # Synthetic environment:
    # - obs ~ N(0, I_4)
    # - action ~ uniform {0, 1}
    # - reward = +1 if action matches sign(sum(obs)), else -1
    # An ideal policy maps sign(sum(obs)) -> action.
    s = torch.randn(4)
    a = torch.randint(0, 2, (1,)).squeeze()
    want = (s.sum() > 0).long()
    r = torch.where(a == want, torch.tensor(1.0), torch.tensor(-1.0))
    return RLExperience.Record(obs=s, action=a, reward=r)


@dataclass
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
    # Frozen reference network: requires_grad_(False) marks these params
    # as static. IFED auto-excludes frozen submodules from the federated
    # state — only the trainable policy.* params are uploaded each round.
    for p in self.ref_model.parameters():
      p.requires_grad_(False)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def preprocess(self, data: RLExperience) -> DRPOContext:
    """Capture ref_model log-probs for the taken actions (no_grad)."""
    ref_logits = self.ref_model(data.obs)
    ref_log_probs = torch.nn.functional.log_softmax(ref_logits, dim=-1)
    ref_log_prob = ref_log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    return DRPOContext(ref_log_prob=ref_log_prob)

  def forward(self, data: RLExperience) -> torch.Tensor:
    """Policy logits over the 2 actions."""
    return self.policy(data.obs)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, ctx: DRPOContext, data: RLExperience) -> torch.Tensor:
    """Reward-weighted gradient and KL penalty against ref_model."""
    # log pi_theta(a | s)
    log_probs = torch.nn.functional.log_softmax(output, dim=-1)
    log_prob = log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)

    # Reward-weighted gradient (maximize expected reward -> minimize negative).
    reward_loss = -(log_prob * data.reward).mean()

    # Forward KL approximation: E_theta[log pi_theta - log pi_ref].
    kl_penalty = (log_prob - ctx.ref_log_prob).mean()

    return reward_loss + self.kl_coeff * kl_penalty

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=2),
      batch_size=32,
      # ref_model is frozen across the whole task — safe to cache.
      preprocess_cache=True,
    )


# ---------------------------------------------------------------------------
# Server callbacks — FedAvg over policy.* only; ref_model.* stays unchanged
# ---------------------------------------------------------------------------

def _split_params(params: Dict[str, torch.Tensor]) -> tuple[dict, dict]:
  """Partition a state_dict into (policy.*, ref_model.*)."""
  policy = {k: v for k, v in params.items() if k.startswith("policy.")}
  ref = {k: v for k, v in params.items() if k.startswith("ref_model.")}
  return policy, ref


def init(model: DRPOModel) -> ServerState:
  """Initial server state: policy and ref_model start from independent random weights."""
  return ServerState(model_params=dict(model.state_dict()), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Send full state_dict to agents; stash ref weights in InterState."""
  _, ref_params = _split_params(server_state.model_params)
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(ref_params=ref_params, round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """FedAvg on policy weights only (frozen ref_model is excluded from the upload)."""
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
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
# Local eager test — `ifed task test .`
# ---------------------------------------------------------------------------

def test():
  """Smoke-test the DRPO plan end-to-end in eager mode."""
  from ifed import federate

  server_state = init(DRPOModel())
  print(f"init() => round={server_state.round}, params={len(server_state.model_params)} tensors")

  # Track initial ref weights so we can assert they don't change.
  _, initial_ref = _split_params(server_state.model_params)

  agent_state, inter_state = prepare(server_state)
  print(f"prepare() => agent: {len(agent_state.params)} tensors, inter.ref: {len(inter_state.ref_params)} tensors")

  def run_agent(name: str) -> AgentState:
    builder = RLExperience()
    dataset = []
    while True:
      r = builder.make()
      if r is None:
        break
      dataset.append(r)
    print(f"{name}: generated {len(dataset)} experiences")
    full = federate(DRPOModel, agent_state, RLExperience=dataset)
    # IFED auto-excludes frozen submodules from the upload during a real
    # federated run. In eager mode `dump_params` returns every named
    # parameter, so we simulate the same filter here for parity.
    policy_only = {k: v for k, v in full.params.items() if not k.startswith("ref_model.")}
    print(f"{name}: federate() => {len(policy_only)} policy tensors (ref_model filtered)")
    return AgentState(params=policy_only, metrics={})

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => {len(aggr_state.params)} averaged policy tensors")

  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}, total params={len(final_state.model_params)}")

  # Sanity-check: ref_model.* weights are unchanged from init.
  _, final_ref = _split_params(final_state.model_params)
  for key in initial_ref:
    assert torch.equal(initial_ref[key], final_ref[key]), f"ref weight {key} changed!"
  print("OK — ref_model.* weights unchanged after federated round")


if __name__ == "__main__":
  test()
