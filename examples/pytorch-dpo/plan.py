"""
DPO — Direct Preference Optimization (Federated PyTorch Example)
================================================================
Two-agent DPO over a synthetic preference dataset. Each agent generates
its own (prompt, chosen, rejected) triples on-the-fly via the `make()`
generator. The synthetic distribution rewards responses that match the
prompt direction — a trivial but learnable preference signal.

Demonstrates:
- DPO log-sigmoid objective with a frozen reference policy
- `preprocess_cache=True` — ref weights are frozen, so per-record
  `ref_chosen_logprob` / `ref_rejected_logprob` can be cached on the agent
  disk across iterations
- `prepare/finalize` thread `ref_params` through `InterState` so the
  server preserves the reference across rounds — IFED auto-excludes the
  frozen `ref_*` submodules from the federated state, so agents only
  upload trainable policy weights
- Generator dataset (`Preference.make`) — no physical dataset file

TorchScript workarounds:
- Flat `nn.Linear` layers (`policy_fc1`, `policy_fc2`, `ref_fc1`,
  `ref_fc2`) instead of nested submodules — the scripted wrapper that
  `torch.jit.script` consumes only sees top-level `nn.Module` attributes.
- `self.beta: float = 0.1` set in `__init__` (instance attribute) — class
  constants don't round-trip through `torch.jit.script`.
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

class Preference(Dataset):
  prompt = field(float, size=8)
  chosen = field(float, size=8)
  rejected = field(float, size=8)

  # Generator state — `counter` persists across make() calls and stops
  # the stream at 200 records per agent.
  counter = state(int)

  def make(self) -> "Optional[Preference.Record]":
    if self.counter >= 200:
      return None
    self.counter += 1
    # Synthetic preference signal:
    # - prompt ~ N(0, I_8)
    # - chosen   = prompt + small noise   (aligned)
    # - rejected = -prompt + small noise  (anti-aligned)
    # An ideal scorer learns to rank `prompt . response > 0` higher.
    p = torch.randn(8)
    c = p + 0.1 * torch.randn(8)
    rj = -p + 0.1 * torch.randn(8)
    return Preference.Record(prompt=p, chosen=c, rejected=rj)


@dataclass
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
    # 8-dim prompt + 8-dim response -> 16 -> 16 -> 1 scalar.
    self.policy_fc1 = nn.Linear(16, 16)
    self.policy_fc2 = nn.Linear(16, 1)

    # Reference (same architecture, frozen).
    self.ref_fc1 = nn.Linear(16, 16)
    self.ref_fc2 = nn.Linear(16, 1)
    # Frozen reference network: requires_grad_(False) marks these params
    # as static. IFED auto-excludes frozen submodules from the federated
    # state — only the trainable policy_* params are uploaded each round.
    for p in self.ref_fc1.parameters():
      p.requires_grad_(False)
    for p in self.ref_fc2.parameters():
      p.requires_grad_(False)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def _policy_score(self, prompt: torch.Tensor, response: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, response], dim=-1)
    h = torch.relu(self.policy_fc1(x))
    return self.policy_fc2(h).squeeze(-1)

  def _ref_score(self, prompt: torch.Tensor, response: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, response], dim=-1)
    h = torch.relu(self.ref_fc1(x))
    return self.ref_fc2(h).squeeze(-1)

  def preprocess(self, data: Preference) -> DPOContext:
    """Capture ref log-probs for both chosen and rejected (no_grad)."""
    return DPOContext(
      ref_chosen_logprob=self._ref_score(data.prompt, data.chosen),
      ref_rejected_logprob=self._ref_score(data.prompt, data.rejected),
    )

  def forward(self, data: Preference) -> torch.Tensor:
    """Return policy log-prob score for the CHOSEN response."""
    return self._policy_score(data.prompt, data.chosen)

  # noinspection PyMethodMayBeStatic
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

    return -torch.nn.functional.logsigmoid(self.beta * (policy_log_ratio - ref_log_ratio)).mean()

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.AdamW(lr=1e-3), local_epochs=2),
      batch_size=32,
      # ref_* layers are frozen for the lifetime of the task — cache
      # preprocess output across iterations on local agent disk.
      preprocess_cache=True,
    )


# ---------------------------------------------------------------------------
# Server callbacks — FedAvg over policy_* only; ref_* stays unchanged
# ---------------------------------------------------------------------------

_REF_PREFIXES = ("ref_fc1.", "ref_fc2.")


def _split_params(params: Dict[str, torch.Tensor]) -> tuple[dict, dict]:
  """Partition a state_dict into (policy_*, ref_*)."""
  policy = {k: v for k, v in params.items() if not any(k.startswith(p) for p in _REF_PREFIXES)}
  ref = {k: v for k, v in params.items() if any(k.startswith(p) for p in _REF_PREFIXES)}
  return policy, ref


def init(model: DPOModel) -> ServerState:
  """Initial server state: random policy and same-arch frozen reference.

  At init time, reference and policy weights are independent random
  init — in a real DPO setup the reference would be loaded from a
  pretrained model.
  """
  return ServerState(model_params=dict(model.state_dict()), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Ship full state_dict (policy_* + ref_*) to agents; stash the ref in InterState."""
  _, ref_params = _split_params(server_state.model_params)
  return (
    AgentState(params=server_state.model_params, metrics={}),
    InterState(ref_params=ref_params, round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """FedAvg on POLICY weights only.

  Frozen reference networks are excluded from the federated state
  upload, so each AgentState already contains only policy_* keys.
  """
  return AggrState(
    params={
      key: torch.stack([s.params[key] for s in agent_states]).mean(dim=0)
      for key in agent_states[0].params
    },
    metrics={},
  )


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Re-attach frozen ref_* weights to the averaged policy."""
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
  """Smoke-test the DPO plan end-to-end in eager mode."""
  from ifed import federate

  server_state = init(DPOModel())
  print(f"init() => round={server_state.round}, params={len(server_state.model_params)} tensors")

  # Track initial ref weights so we can assert they don't change.
  _, initial_ref = _split_params(server_state.model_params)

  agent_state, inter_state = prepare(server_state)
  print(f"prepare() => agent: {len(agent_state.params)} tensors, inter.ref: {len(inter_state.ref_params)} tensors")

  def run_agent(name: str) -> AgentState:
    builder = Preference()
    dataset = []
    while True:
      r = builder.make()
      if r is None:
        break
      dataset.append(r)
    print(f"{name}: generated {len(dataset)} preference triples")
    full = federate(DPOModel, agent_state, Preference=dataset)
    # IFED auto-excludes frozen submodules from the upload during a real
    # federated run. In eager mode `dump_params` returns every named
    # parameter, so we simulate the same filter here for parity.
    policy_only = {k: v for k, v in full.params.items()
                   if not any(k.startswith(p) for p in _REF_PREFIXES)}
    print(f"{name}: federate() => {len(policy_only)} policy tensors (ref filtered)")
    return AgentState(params=policy_only, metrics={})

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  print(f"aggregate() => {len(aggr_state.params)} averaged policy tensors")

  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}, total params={len(final_state.model_params)}")

  # Sanity-check: ref_* weights are unchanged from init.
  _, final_ref = _split_params(final_state.model_params)
  for key in initial_ref:
    assert torch.equal(initial_ref[key], final_ref[key]), f"ref weight {key} changed!"
  print("OK — ref_* weights unchanged after federated round")


if __name__ == "__main__":
  test()
