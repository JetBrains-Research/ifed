"""
PPO with Auxiliary Baseline — Multi-Dataset preprocess() Example
=================================================================
Two-agent PPO that demonstrates how `preprocess()` can consume MULTIPLE
datasets simultaneously. The trajectory rollout (Trajectory) is paired
row-by-row with a precomputed value baseline (Baseline) — and BOTH are
folded into the per-record context tensors used by `loss()`.

Why split a baseline out of the trajectory?
-------------------------------------------
In real RL pipelines the value baseline is often produced by a separate
critic network, a moving-average target, or even a simulation oracle —
and may live in its own data store. Decoupling it from the trajectory
rollout lets you regenerate or backfill the baseline independently of
the rollouts.

What this plan demonstrates:
- `preprocess(self, traj, aux)` — TWO Dataset-typed parameters fed to a
  single preprocess pass. The compiler routes them via
  `preprocess_params: ["Trajectory", "Baseline"]` in `config.json`.
- The two datasets are aligned row-by-row (i-th Trajectory row pairs
  with the i-th Baseline row). The C++ training loop truncates both
  datasets to `min(N_traj, N_baseline)` — see "Same-N constraint" below.
- `forward()` and `loss()` consume only the Trajectory dataset; the
  Baseline is purely a 'preprocess' input.
- Both datasets are produced by generator builders (`make()`), so no
  physical files are needed.

Same-N constraint:
- All datasets loaded for a federated round are truncated to the
  minimum record count across them. The 'preprocess' (and forward / loss)
  args are then sliced by a shared per-batch index tensor, so the i-th
  Trajectory record always pairs with the i-th Baseline record.
- Here both generators emit exactly 64 records, matching by design.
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
# Datasets — two generators with matching cardinality
# ---------------------------------------------------------------------------

class Trajectory(Dataset):
  """Per-step rollout: observation, action, reward, behavior log-prob."""
  obs = field(float, size=4)
  action = field(int)
  reward = field(float)
  old_log_prob = field(float)

  # Generator state — emit exactly 64 records per agent.
  counter = state(int)

  def make(self) -> "Optional[Trajectory.Record]":
    if self.counter >= 64:
      return None
    self.counter += 1
    s = torch.randn(4)
    a = torch.randint(0, 2, (1,)).squeeze()
    want = (s.sum() > 0).long()
    r = torch.where(a == want, torch.tensor(1.0), torch.tensor(-1.0))
    olp = torch.tensor(-0.6931)  # log(0.5) — uniform behavior policy
    return Trajectory.Record(obs=s, action=a, reward=r, old_log_prob=olp)


class Baseline(Dataset):
  """Per-step auxiliary signal: a precomputed value estimate (e.g., from a
  separate critic network or a Monte-Carlo rollout). `preprocess()` pairs
  it row-by-row with the Trajectory reward to derive the advantage.
  """
  state_value = field(float)

  # Same cardinality as Trajectory — 64 records per agent.
  counter = state(int)

  def make(self) -> "Optional[Baseline.Record]":
    if self.counter >= 64:
      return None
    self.counter += 1
    # Noisy critic estimate centred around 0.
    sv = torch.randn(()) * 0.1
    return Baseline.Record(state_value=sv)


@dataclass
class PPOContext:
  """Context produced by preprocess() — survives the TorchScript boundary
  as Dict[str, Tensor] and is sliced row-by-row inside the training loop.
  """
  advantage: torch.Tensor
  old_value: torch.Tensor


# ---------------------------------------------------------------------------
# PPO Model — preprocess() consumes BOTH datasets, forward+loss only one
# ---------------------------------------------------------------------------

class PPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.clip_eps: float = 0.2
    self.value_coef: float = 0.5
    self.shared = nn.Linear(4, 32)
    self.actor = nn.Linear(32, 2)
    self.critic = nn.Linear(32, 1)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  # NOTE: preprocess() comes BEFORE forward() — this is the project's
  # convention for RL plans (preprocess runs first at training time).
  # noinspection PyMethodMayBeStatic
  def preprocess(self, traj: Trajectory, aux: Baseline) -> PPOContext:
    """Build per-record context from BOTH datasets.

    Combines:
    - `traj.reward`     — actual rollout reward (the realized return).
    - `aux.state_value` — precomputed value baseline from an external
      source. Doubles as `old_value` for any future value-clip term.

    Advantage is the simplest form: return - baseline. In real PPO this
    is GAE; here we keep it minimal to focus on the two-dataset wiring —
    one column from each dataset row.

    Note that the policy/critic weights are NOT consulted — we use the
    auxiliary dataset as the authoritative baseline source, illustrating
    the use case where the baseline lives outside the model itself.
    """
    advantage = traj.reward - aux.state_value
    old_value = aux.state_value
    return PPOContext(advantage=advantage, old_value=old_value)

  def forward(self, data: Trajectory) -> torch.Tensor:
    """Return [batch, 3] tensor: columns 0..1 = action logits, column 2 = value."""
    h = torch.relu(self.shared(data.obs))
    return torch.cat([self.actor(h), self.critic(h)], dim=-1)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, ctx: PPOContext, data: Trajectory) -> torch.Tensor:
    action_logits = output[:, :2]
    value = output[:, 2]

    log_probs = torch.nn.functional.log_softmax(action_logits, dim=-1)
    new_log_prob = log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    ratio = torch.exp(new_log_prob - data.old_log_prob)
    unclipped = ratio * ctx.advantage
    clipped = torch.clamp(ratio, 1.0 - self.clip_eps, 1.0 + self.clip_eps) * ctx.advantage
    policy_loss = -torch.min(unclipped, clipped).mean()

    # Value regression loss — fit current critic to data.reward (single-step
    # return). The auxiliary `old_value` is not used here in this minimal
    # demo, but a clipped value loss `|value - clip(old_value..)|` is a
    # natural extension.
    value_loss = torch.nn.functional.mse_loss(value, data.reward)

    return policy_loss + self.value_coef * value_loss

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=3),
      batch_size=16,
      # The advantage is computed entirely from the (constant for one
      # round) Baseline dataset, so it would in principle be cacheable —
      # but caching only pays off when preprocess output is invariant
      # across iterations. Here the Baseline is regenerated per round
      # (the `counter` state resets), so leave caching off.
      preprocess_cache=False,
    )


# ---------------------------------------------------------------------------
# Server callbacks — standard FedAvg (same as the single-dataset PPO example)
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
    # Materialize BOTH datasets via their generators. The `counter` state
    # on each Dataset class persists across make() calls and stops the
    # stream after 64 records — so traj_data and aux_data have the same N.
    traj_builder = Trajectory()
    traj_data = []
    while True:
      r = traj_builder.make()
      if r is None:
        break
      traj_data.append(r)

    aux_builder = Baseline()
    aux_data = []
    while True:
      r = aux_builder.make()
      if r is None:
        break
      aux_data.append(r)

    print(f"{name}: generated {len(traj_data)} trajectory steps, {len(aux_data)} baseline rows")
    assert len(traj_data) == len(aux_data), "Trajectory and Baseline must match in N"

    # Pass BOTH datasets to federate() as keyword arguments, matching the
    # Dataset class names referenced by the model's preprocess/forward/loss.
    result = federate(
      PPOModel,
      agent_state,
      Trajectory=traj_data,
      Baseline=aux_data,
    )
    print(f"{name}: federate() => {len(result.params)} tensors")
    return result

  s1 = run_agent("agent 1")
  s2 = run_agent("agent 2")
  aggr = aggregate([s1, s2])
  final_state = finalize(aggr, inter_state)
  print(f"finalize() => round={final_state.round}")


if __name__ == "__main__":
  test()
