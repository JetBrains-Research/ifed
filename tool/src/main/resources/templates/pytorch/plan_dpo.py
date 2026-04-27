"""
DPO — Direct Preference Optimization (Federated PyTorch Plan)
=============================================================
Preference-based alignment: given (prompt, chosen, rejected) triples,
train a policy that prefers `chosen` over `rejected` relative to a
FROZEN reference policy. No reward model is required.

Reference-model pattern
-----------------------
The model carries two parallel linear scoring stacks:
- `self.policy_*`    — trainable policy params
- `self.ref_*`       — frozen (requires_grad_(False)) reference params

Both are flat `nn.Linear` layers (not nested submodules) so the
TorchScript compiler can see them in a single class definition.
`compile_plan.py` auto-detects the frozen `ref_*` params and adds their
prefixes to `exclude_param_prefixes` in config.json — the C++ training
loop filters them out of saved weights, so agents only upload policy
updates.

The server carries the reference weights forward across iterations via
InterState. `finalize()` merges averaged policy weights with the
unchanged ref_* weights.

`preprocess_cache=True` is safe here: the reference is truly frozen, so
the per-record `ref_chosen_logprob` / `ref_rejected_logprob` values do
NOT depend on any iteration-mutable state once the ref weights are loaded.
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

class Preference(Dataset):
  prompt = field(float, size=32)
  chosen = field(float, size=32)
  rejected = field(float, size=32)


@context
class DPOContext:
  ref_chosen_logprob: torch.Tensor
  ref_rejected_logprob: torch.Tensor


# ---------------------------------------------------------------------------
# DPO Model — policy + frozen reference, kept flat for TorchScript
# ---------------------------------------------------------------------------

class DPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    # DPO temperature coefficient (instance attribute -> module constant).
    self.beta: float = 0.1

    # Policy: two-layer scorer over (prompt ++ response).
    # 32-dim prompt + 32-dim response -> 64 -> 32 -> 1 scalar.
    self.policy_fc1 = nn.Linear(64, 32)
    self.policy_fc2 = nn.Linear(32, 1)

    # Reference (same architecture, frozen).
    self.ref_fc1 = nn.Linear(64, 32)
    self.ref_fc2 = nn.Linear(32, 1)
    # Freeze reference params — compile_plan detects this and adds
    # exclude_param_prefixes=["ref_fc1.", "ref_fc2."] to config.json.
    for p in self.ref_fc1.parameters():
      p.requires_grad_(False)
    for p in self.ref_fc2.parameters():
      p.requires_grad_(False)

  def _policy_score(self, prompt: torch.Tensor, response: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, response], dim=-1)
    h = torch.relu(self.policy_fc1(x))
    return self.policy_fc2(h).squeeze(-1)

  def _ref_score(self, prompt: torch.Tensor, response: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, response], dim=-1)
    h = torch.relu(self.ref_fc1(x))
    return self.ref_fc2(h).squeeze(-1)

  def forward(self, data: Preference) -> torch.Tensor:
    """Return policy log-prob score for the CHOSEN response."""
    return self._policy_score(data.prompt, data.chosen)

  def preprocess(self, data: Preference) -> DPOContext:
    """Capture ref log-probs for both chosen and rejected (no_grad)."""
    return DPOContext(
      ref_chosen_logprob=self._ref_score(data.prompt, data.chosen),
      ref_rejected_logprob=self._ref_score(data.prompt, data.rejected),
    )

  def loss(self, output: torch.Tensor, ctx: DPOContext, data: Preference) -> torch.Tensor:
    """DPO preference loss:

      -log sigmoid(beta * (log pi_theta(chosen)/pi_theta(rejected)
                           - log pi_ref(chosen)/pi_ref(rejected)))
    """
    # Run policy on rejected inside loss() — this second forward pass is
    # within the autograd tape, adding the rejected gradient path.
    policy_rejected = self._policy_score(data.prompt, data.rejected)

    policy_log_ratio = output - policy_rejected
    ref_log_ratio = ctx.ref_chosen_logprob - ctx.ref_rejected_logprob

    return -F.logsigmoid(self.beta * (policy_log_ratio - ref_log_ratio)).mean()

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.AdamW(lr=1e-5),
      local_epochs=1,
      batch_size=16,
      # ref_* layers are frozen for the lifetime of the task — cache
      # preprocess output across iterations on local agent disk.
      preprocess_cache=True,
    )


# ---------------------------------------------------------------------------
# Server callbacks
# ---------------------------------------------------------------------------

_REF_PREFIXES = ("ref_fc1.", "ref_fc2.")


def _split_params(params: dict[str, torch.Tensor]) -> tuple[dict, dict]:
  """Partition a state_dict into (policy_*, ref_*)."""
  policy = {k: v for k, v in params.items() if not any(k.startswith(p) for p in _REF_PREFIXES)}
  ref = {k: v for k, v in params.items() if any(k.startswith(p) for p in _REF_PREFIXES)}
  return policy, ref


def init() -> ServerState:
  """Initial server state: random policy + same-arch frozen reference.

  At init time, reference and policy weights are independent random
  init — the user may wish to initialize ref from a pretrained model in
  their own variant.
  """
  model = DPOModel()
  return ServerState(model_params=dict(model.state_dict()), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Ship full state_dict (policy_* + ref_*) to agents.

  Agents need both: policy_* for training, ref_* for `preprocess()`.
  InterState carries ref_* weights so `finalize()` can re-attach them
  after aggregation (which only saw the trainable policy weights).
  """
  _, ref_params = _split_params(server_state.model_params)
  return (
    AgentState(server_state.model_params),
    InterState(ref_params=ref_params, round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """FedAvg on POLICY weights only.

  Agents are configured to filter out `ref_*` (via
  exclude_param_prefixes), so each AgentState contains only policy_* keys.
  """
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Re-attach frozen ref_* weights to the averaged policy."""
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
  """Smoke-test the DPO plan end-to-end in eager mode."""
  from ifed import federate

  server_state = init()
  print(f"init() => round={server_state.round}, params={len(server_state.model_params)} tensors")

  agent_state, inter_state = prepare(server_state)
  print(f"prepare() => agent: {len(agent_state)} tensors, inter.ref: {len(inter_state.ref_params)} tensors")

  def run_agent(name: str) -> AgentState:
    n = 8
    dataset = [
      Preference.Record(
        prompt=torch.randn(32),
        chosen=torch.randn(32),
        rejected=torch.randn(32),
      )
      for _ in range(n)
    ]
    print(f"{name}: dataset = {n} preference triples")
    full = federate(DPOModel, agent_state, Preference=dataset)
    # Simulate the C++ save filter: drop ref_* keys from the contribution.
    policy_only = {k: v for k, v in full.items() if not any(k.startswith(p) for p in _REF_PREFIXES)}
    print(f"{name}: federate() => {len(policy_only)} policy tensors (ref filtered)")
    return AgentState(policy_only)

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => {len(aggr_state)} averaged tensors")
  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}, total params={len(final_state.model_params)}")


if __name__ == "__main__":
  test()
