"""
DPO — Direct Preference Optimization (Federated PyTorch Example)
================================================================
Two-agent DPO over a synthetic preference dataset. Each agent generates
(prompt, chosen, rejected) triples on-the-fly inside `source()`. The
synthetic distribution rewards responses that match the prompt
direction — a trivial but learnable preference signal.

Demonstrates:
- DPO log-sigmoid objective with a frozen reference policy
- Generator `source()` that synthesizes preference triples and computes
  reference log-probs under the frozen ref policy, returned as extra keys
- `prepare/finalize` thread `ref_params` through `InterState` so the
  server preserves the reference across rounds — IFED auto-excludes the
  frozen `ref_*` submodules from the federated state, so agents only
  upload trainable policy weights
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
# DPO Model — policy + frozen reference, kept flat for TorchScript
# ---------------------------------------------------------------------------

class DPOModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.AdamW(lr=1e-3), local_epochs=2),
      batch_size=32,
    )
    # DPO temperature coefficient (instance attribute -> module constant).
    self.beta: float = 0.1

    # Policy: two-layer scorer over (prompt ++ response).
    # 8-dim prompt + 8-dim response -> 16 -> 16 -> 1 scalar.
    self.policy_fc1 = nn.Linear(16, 16)
    self.policy_fc2 = nn.Linear(16, 1)

    # Frozen reference (same architecture, independent random init).
    self.ref_fc1 = nn.Linear(16, 16)
    self.ref_fc2 = nn.Linear(16, 1)
    for p in self.ref_fc1.parameters():
      p.requires_grad_(False)
    for p in self.ref_fc2.parameters():
      p.requires_grad_(False)

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    sc: Dict[str, float] = {}
    hist: Dict[str, List[float]] = {}
    return AgentState(params=dump_params(self), metrics=MetricsBundle(scalars=sc, histograms=hist))

  def _policy_score(self, prompt: torch.Tensor, response: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, response], dim=-1)
    h = torch.relu(self.policy_fc1(x))
    return self.policy_fc2(h).squeeze(-1)

  def _ref_score(self, prompt: torch.Tensor, response: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, response], dim=-1)
    h = torch.relu(self.ref_fc1(x))
    return self.ref_fc2(h).squeeze(-1)

  def source(self) -> Dict[str, torch.Tensor]:
    # Synthetic preferences: chosen aligns with the prompt, rejected opposes it.
    n = 128
    prompt = torch.randn(n, 8)
    chosen = prompt + 0.1 * torch.randn(n, 8)
    rejected = -prompt + 0.1 * torch.randn(n, 8)
    dev = self.policy_fc1.weight.device
    ref_chosen = self._ref_score(prompt.to(dev), chosen.to(dev))
    ref_rejected = self._ref_score(prompt.to(dev), rejected.to(dev))
    return {
      "prompt": prompt,
      "chosen": chosen,
      "rejected": rejected,
      "ref_chosen_logprob": ref_chosen.cpu(),
      "ref_rejected_logprob": ref_rejected.cpu(),
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    """Return policy log-prob score for the CHOSEN response."""
    return self._policy_score(data['prompt'], data['chosen'])

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    """DPO preference loss:

      -log sigmoid(beta * (log pi_theta(chosen)/pi_theta(rejected)
                           - log pi_ref(chosen)/pi_ref(rejected)))
    """
    policy_rejected = self._policy_score(data['prompt'], data['rejected'])

    policy_log_ratio = output - policy_rejected
    ref_log_ratio = data['ref_chosen_logprob'] - data['ref_rejected_logprob']

    return -torch.nn.functional.logsigmoid(self.beta * (policy_log_ratio - ref_log_ratio)).mean()


# ---------------------------------------------------------------------------
# Server callbacks — FedAvg over policy_* only; ref_* stays unchanged
# ---------------------------------------------------------------------------

_REF_PREFIXES = ("ref_fc1.", "ref_fc2.")


def _split_params(params: Dict[str, torch.Tensor]) -> tuple[dict, dict]:
  """Partition a state_dict into (policy_*, ref_*)."""
  policy = {k: v for k, v in params.items() if not any(k.startswith(p) for p in _REF_PREFIXES)}
  ref = {k: v for k, v in params.items() if any(k.startswith(p) for p in _REF_PREFIXES)}
  return policy, ref


def init(dir: Optional[Path]) -> ServerState:
  # Reference-model plan: the frozen ref derives from the initial weights, so seed them.
  return ServerState(model_params=dict(DPOModel().state_dict()), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Ship full state_dict (policy_* + ref_*) to agents; stash the ref in InterState."""
  _, ref_params = _split_params(server_state.model_params)
  return (
    AgentState(params=server_state.model_params, metrics=MetricsBundle(scalars={}, histograms={})),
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
    metrics=MetricsBundle(scalars={}, histograms={}),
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
# Local eager test — `ifed task play .`
# ---------------------------------------------------------------------------

if __name__ == "__main__":
  from ifed_player import play

  play(__file__, agents=2)
