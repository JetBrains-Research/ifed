"""
KTO — Kahneman-Tversky Optimization (Federated PyTorch Example)
===============================================================
Two-agent KTO over a synthetic UNPAIRED preference dataset. Each agent
generates its own (prompt, completion, label) records — unlike DPO,
records are NOT paired (chosen, rejected). Demonstrates the prospect-theoretic
asymmetric loss plus a federated communication pattern that
does not appear in any other IFED example: per-agent label COUNTS flow
up through the state-dict, the server SUMS them across the federation,
and BROADCASTS a globally balanced lambda_U back to every agent for the
next iteration.

Demonstrates:
- KTO prospect-theoretic asymmetric loss:
    desirable:    lambda_D * (1 - sigmoid(r - z_0))
    undesirable:  lambda_U * (1 - sigmoid(z_0 - r))
  where r = beta * (log pi_theta(y|x) - log pi_ref(y|x)) and z_0 is a
  detached batch-rolled KL anchor (uses torch.roll on the completion
  tensor to estimate KL(pi_theta || pi_ref) from mismatched pairs).
- Federated lambda computation via state-dict buffers:
    * count_d / count_u — accumulated in preprocess(), SUM-aggregated
      server-side via a per-key aggregation strategy (NEW pattern; all
      other keys still use FedAvg mean).
    * lambda_d / lambda_u — broadcast from server to agent via prepare()
      overwriting the buffer values. On iteration 1 they default to
      1.0/1.0 (no counts yet); from iteration 2 they reflect the
      federation-wide class balance.
- Frozen reference policy: ref_fc1 / ref_fc2 layers have
  requires_grad_(False); IFED auto-excludes the frozen submodules from
  the federated state, so only trainable policy_* params are uploaded.
- Preprocess_cache=False (intentional): the matched ref score IS frozen
  and would be safe to cache (see pytorch-dpo for that). Keeping it
  disabled here keeps the example focused on the lambda-broadcast
  pattern — only one new idea per example.

TorchScript workarounds:
- Flat nn.Linear layers (policy_fc1/policy_fc2, ref_fc1/ref_fc2) instead
  of nested submodules — the scripted wrapper that `torch.jit.script`
  consumes only sees top-level `nn.Module` attributes.
- self.beta: float = 0.1 set in __init__ (instance attribute) — class
  constants don't round-trip through torch.jit.script.
- Count_*, lambda_* are 0-dim float nn.Parameter tensors; scalar-tensor
  arithmetic broadcasts cleanly inside scripted preprocess()/loss().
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

class KTOPreference(Dataset):
  prompt = field(float, size=8)
  completion = field(float, size=8)
  label = field(int)  # 0 = undesirable, 1 = desirable

  # Generator state — `counter` persists across make() calls and bounds
  # the stream at 200 records per agent.
  counter = state(int)

  def make(self) -> "Optional[KTOPreference.Record]":
    if self.counter >= 200:
      return None
    self.counter += 1
    # Synthetic IMBALANCED distribution: 70% desirable, 30% undesirable
    # per agent. Across 2 agents x 200 records, the federation sees ~280
    # desirable and ~120 undesirable, giving lambda_U ~ 2.33 once the
    # server's count broadcast kicks in (iteration 2+).
    p = torch.randn(8)
    desirable = (torch.rand(1) < 0.7).long().squeeze()
    sign = torch.where(desirable > 0, torch.tensor(1.0), torch.tensor(-1.0))
    c = sign * p + 0.1 * torch.randn(8)
    return KTOPreference.Record(prompt=p, completion=c, label=desirable)


@dataclass
class KTOContext:
  """Matched-pair reference score (recomputed every iteration since
  preprocess_cache=False — see plan docstring for rationale)."""
  ref_logprob: torch.Tensor


# ---------------------------------------------------------------------------
# KTO Model — policy + frozen reference + federated count/lambda buffers
# ---------------------------------------------------------------------------

class KTOModel(nn.Module):
  def __init__(self):
    super().__init__()
    # KTO temperature coefficient (instance attribute -> module constant).
    self.beta: float = 0.1

    # Policy: two-layer scorer over (prompt ++ completion).
    # 8-dim prompt + 8-dim completion -> 16 -> 16 -> 1 scalar.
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

    # === Federated lambda parameters =====================================
    # count_d / count_u: per-agent label counts. preprocess() accumulates
    # them across batches; the agent uploads them as part of its
    # federated state; the server's aggregate() SUMS them (not averages);
    # prepare() reads the prior round's totals, computes a new lambda_U,
    # writes it into `lambda_u`, and RESETS the counts to zero before
    # shipping.
    #
    # These MUST be nn.Parameter (not register_buffer): IFED's federated
    # state ships trainable parameters, while buffers stay agent-local.
    # They stay requires_grad=True so they aren't treated as frozen and
    # excluded from the upload. The optimizer never updates them: they're
    # not in the loss graph, so .grad is None and Adam (weight_decay=0)
    # is a no-op on them.
    # ====================================================================
    self.count_d = nn.Parameter(torch.tensor(0.0))
    self.count_u = nn.Parameter(torch.tensor(0.0))
    self.lambda_d = nn.Parameter(torch.tensor(1.0))
    self.lambda_u = nn.Parameter(torch.tensor(1.0))

  def load(self, state: AgentState) -> None:
    load_params(self, state.params)

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics={"_": 0.0})

  def _policy_score(self, prompt: torch.Tensor, completion: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, completion], dim=-1)
    h = torch.relu(self.policy_fc1(x))
    return self.policy_fc2(h).squeeze(-1)

  def _ref_score(self, prompt: torch.Tensor, completion: torch.Tensor) -> torch.Tensor:
    x = torch.cat([prompt, completion], dim=-1)
    h = torch.relu(self.ref_fc1(x))
    return self.ref_fc2(h).squeeze(-1)

  def preprocess(self, data: KTOPreference) -> KTOContext:
    """Cache the matched reference score AND accumulate label counts.

    preprocess() runs chunked under torch.no_grad(), so accumulating
    into the count_* parameters across chunks is safe — they end the
    iteration holding the agent's local total. prepare() resets them
    to zero each iteration.

    Counts are stored as float because nn.Parameter requires a floating
    dtype (autograd-only). data.label is int64; .float() casts to float32.
    """
    self.count_d.add_(data.label.float().sum())
    self.count_u.add_((1.0 - data.label.float()).sum())
    return KTOContext(ref_logprob=self._ref_score(data.prompt, data.completion))

  def forward(self, data: KTOPreference) -> torch.Tensor:
    """Policy log-prob score for the matched (prompt, completion) pair."""
    return self._policy_score(data.prompt, data.completion)

  # noinspection PyMethodMayBeStatic
  def loss(self, output: torch.Tensor, ctx: KTOContext, data: KTOPreference) -> torch.Tensor:
    """KTO prospect-theoretic asymmetric loss with batch-rolled z_0.

    Per record:
      r   = beta * (log pi_theta(y|x) - log pi_ref(y|x))    # implicit reward
      z_0 = max(0, beta * mean over rolled batch ...)       # detached KL anchor
      desirable:    lambda_D * (1 - sigmoid(r - z_0))
      undesirable:  lambda_U * (1 - sigmoid(z_0 - r))
    """
    # KL anchor z_0 from rolled mismatch. Rolling the completion by one
    # position gives a "mismatched" (prompt_i, completion_(i+1)) pair.
    # The mean reward across these mismatches estimates beta * KL(pi_theta
    # || pi_ref); torch.clamp(min=0) caps it at the paper's max(0, *);
    # .detach() prevents z_0 from receiving gradient.
    comp_rolled = torch.roll(data.completion, shifts=1, dims=0)
    policy_rolled = self._policy_score(data.prompt, comp_rolled)
    ref_rolled = self._ref_score(data.prompt, comp_rolled)
    z_0 = torch.clamp(self.beta * (policy_rolled - ref_rolled).mean(), min=0.0).detach()

    # Implicit reward on the matched pair.
    r = self.beta * (output - ctx.ref_logprob)

    # Asymmetric loss masked by the int label (cast to float for math).
    label_f = data.label.float()
    desirable_term = self.lambda_d * (1.0 - torch.sigmoid(r - z_0))
    undesirable_term = self.lambda_u * (1.0 - torch.sigmoid(z_0 - r))
    return (label_f * desirable_term + (1.0 - label_f) * undesirable_term).mean()

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      # Adam (not AdamW) so weight_decay=0 leaves the count_* / lambda_*
      # parameters untouched. They have no gradient path; Adam with
      # weight_decay=0 is a no-op on parameters whose grad is None.
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=1e-3), local_epochs=2),
      batch_size=32,
      # Disabled — see plan docstring. The matched ref score IS cacheable
      # (see pytorch-dpo); we keep this off to keep the example focused
      # on the federated lambda-broadcast pattern.
      preprocess_cache=False,
    )


# ---------------------------------------------------------------------------
# Server callbacks — federated count + lambda broadcast
# ---------------------------------------------------------------------------

_REF_PREFIXES = ("ref_fc1.", "ref_fc2.")
_COUNT_KEYS = ("count_d", "count_u")


def _split_params(params: Dict[str, torch.Tensor]) -> tuple[dict, dict]:
  """Partition a state_dict into (everything-except-ref, ref_*)."""
  policy = {k: v for k, v in params.items() if not any(k.startswith(p) for p in _REF_PREFIXES)}
  ref = {k: v for k, v in params.items() if any(k.startswith(p) for p in _REF_PREFIXES)}
  return policy, ref


def init(model: KTOModel) -> ServerState:
  """Initial server state: random policy + same-arch frozen reference,
  zero counts, and lambda_D = lambda_U = 1.0 (balanced default)."""
  return ServerState(model_params=dict(model.state_dict()), round=0)


def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  """Compute new lambda_U from prior counts; reset counts; ship full state.

  On iteration 1 the counts are zero (init() defaults), so lambda
  defaults to 1.0/1.0 — agents train under the balanced KTO baseline.
  From iteration 2 onwards the previous round's federated SUMs in
  count_d/count_u drive the formula `lambda_U = n_D / n_U`, which the
  paper recommends keeping in [1, 4/3] times the natural ratio.
  """
  params = dict(server_state.model_params)

  n_d = int(params["count_d"].item())
  n_u = int(params["count_u"].item())
  if n_d > 0 and n_u > 0:
    params["lambda_d"] = torch.tensor(1.0)
    params["lambda_u"] = torch.tensor(float(n_d) / float(n_u))

  # Reset count parameters — agents accumulate fresh counts in
  # preprocess() this iteration. Without the reset, every iteration
  # would SUM into stale state and lambda_U would drift away from the
  # true ratio.
  params["count_d"] = torch.tensor(0.0)
  params["count_u"] = torch.tensor(0.0)

  _, ref_params = _split_params(params)
  return (
    AgentState(params=params, metrics={}),
    InterState(ref_params=ref_params, round=server_state.round),
  )


def aggregate(agent_states: list[AgentState]) -> AggrState:
  """SUM count_*, MEAN everything else.

  Per-key aggregation strategy is the new pattern this example
  demonstrates. Counts must be summed (the federation total is the
  sum of per-agent locals). Policy weights use FedAvg (mean). Lambda
  buffers are uniform across agents (set by prepare()), so mean is
  identity-preserving.
  """
  result: Dict[str, torch.Tensor] = {}
  for key in agent_states[0].params:
    stacked = torch.stack([s.params[key] for s in agent_states])
    if key in _COUNT_KEYS:
      result[key] = stacked.sum(dim=0)
    else:
      result[key] = stacked.mean(dim=0)
  return AggrState(params=result, metrics={})


def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  """Re-attach frozen ref_* weights to the aggregated policy/counts/lambdas."""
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
  """Smoke-test the KTO plan in eager mode.

  Runs ONE federated iteration end-to-end, then calls prepare() AGAIN on
  the resulting state to demonstrate the lambda-broadcast kicking in.
  """
  from ifed import federate

  server_state = init(KTOModel())
  print(f"init() => round={server_state.round}, "
        f"params={len(server_state.model_params)} tensors, "
        f"lambda_D={server_state.model_params['lambda_d'].item():.3f}, "
        f"lambda_U={server_state.model_params['lambda_u'].item():.3f}")

  _, initial_ref = _split_params(server_state.model_params)

  # ----- iteration 1: lambdas default to 1.0/1.0 (no counts yet) -------
  agent_state, inter_state = prepare(server_state)
  print(f"prepare() iter 1 => "
        f"lambda_D={agent_state.params['lambda_d'].item():.3f}, "
        f"lambda_U={agent_state.params['lambda_u'].item():.3f}")

  def run_agent(name: str) -> AgentState:
    builder = KTOPreference()
    dataset = []
    while True:
      r = builder.make()
      if r is None:
        break
      dataset.append(r)
    n_d = sum(int(r.label.item()) for r in dataset)
    n_u = len(dataset) - n_d
    print(f"{name}: generated {len(dataset)} preferences "
          f"({n_d} desirable, {n_u} undesirable)")
    full = federate(KTOModel, agent_state, KTOPreference=dataset)
    # IFED auto-excludes frozen submodules from the upload during a real
    # federated run. In eager mode `dump_params` returns every named
    # parameter, so we simulate the same filter here for parity.
    policy_only = {k: v for k, v in full.params.items()
                   if not any(k.startswith(p) for p in _REF_PREFIXES)}
    print(f"{name}: federate() => {len(policy_only)} tensors "
          f"(local count_d={int(policy_only['count_d'].item())}, "
          f"count_u={int(policy_only['count_u'].item())})")
    return AgentState(params=policy_only, metrics={})

  agent_state1 = run_agent("agent 1")
  agent_state2 = run_agent("agent 2")

  aggr_state = aggregate([agent_state1, agent_state2])
  total_d = int(aggr_state.params['count_d'].item())
  total_u = int(aggr_state.params['count_u'].item())
  print(f"aggregate() => federation count_d={total_d}, count_u={total_u} "
        f"(SUM, not MEAN)")

  final_state = finalize(aggr_state, inter_state)
  print(f"finalize() => round={final_state.round}, "
        f"total params={len(final_state.model_params)}")

  # ----- iteration 2: prepare() now sees federation counts -> broadcasts lambda
  agent_state_2, _ = prepare(final_state)
  print(f"prepare() iter 2 => "
        f"lambda_D={agent_state_2.params['lambda_d'].item():.3f}, "
        f"lambda_U={agent_state_2.params['lambda_u'].item():.3f} "
        f"(federated count broadcast)")

  # Sanity-check: ref_* weights are unchanged from init.
  _, final_ref = _split_params(final_state.model_params)
  for key in initial_ref:
    assert torch.equal(initial_ref[key], final_ref[key]), f"ref weight {key} changed!"
  print("OK — ref_* weights unchanged after federated round")


if __name__ == "__main__":
  test()
