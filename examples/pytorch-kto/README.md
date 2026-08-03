# KTO — Kahneman-Tversky Optimization

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / KTO — Kahneman-Tversky Optimization

Federated KTO example. Two agents each synthesize their own batch of
`(prompt, completion, label)` records, train a policy scorer with the
prospect-theoretic KTO loss against a frozen reference, and the server
averages policy weights via FedAvg. Unlike DPO, records are NOT paired
(no `chosen` / `rejected`); the KL anchor `z_0` is estimated batch-wise
from rolled mismatched (prompt, completion) pairs.

The example also demonstrates a **federated communication pattern**:
per-agent label counts are uploaded as state-dict tensors, the server
SUMs them across the federation, and BROADCASTs a globally-balanced
`lambda_U` back to every agent for the next iteration.

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **KTO prospect-theoretic loss**:
  - desirable: `lambda_D * (1 - sigmoid(r - z_0))`
  - undesirable: `lambda_U * (1 - sigmoid(z_0 - r))`
  - where `r = beta * (log pi_theta(y|x) - log pi_ref(y|x))` and `z_0`
    is the detached batch-mean over rolled completions
    (`torch.roll(data['completion'], shifts=1, dims=0)`).
- **Reference log-probs computed in `source()`** — the model's
  `source(self, ds) -> Dict[str, torch.Tensor]` runs once per round,
  before training, under `torch.no_grad()` in `eval()` mode. It scores
  every record against the frozen reference and returns `ref_logprob` as
  an extra key in the training dict. `loss()` reads it back as
  `data['ref_logprob']`. Because the reference is frozen (see below) its
  log-probs are stable across the whole round.
- **Federated lambda computation** — the substantive federated pattern in
  this example. Four `nn.Parameter` scalars flow through the federated
  state-dict:
  - `count_d` / `count_u` — per-agent label counts. `source()`
    accumulates them across the agent's full data; `aggregate()` SUMS
    them across agents (not the usual FedAvg mean).
  - `lambda_d` / `lambda_u` — broadcast from server to agent via
    `prepare()` overwriting the parameter values. Iteration 1 defaults
    to 1.0/1.0; from iteration 2 they reflect `lambda_U = sum(n_D) / sum(n_U)`.

  These are `nn.Parameter` (not `register_buffer`) because IFED's
  federated state ships trainable parameters, while buffers stay
  agent-local. They stay `requires_grad=True` so they aren't treated as
  frozen and excluded from the upload; the optimizer never updates them
  because `.grad` stays None (no gradient path through the loss).
  `Optimizer.Adam(weight_decay=0)` keeps them stable.
- **Frozen reference policy**: `ref_fc1` / `ref_fc2` are loaded from
  `ref_fc1.pt` / `ref_fc2.pt` in `__init__` and set to
  `requires_grad_(False)`. IFED auto-excludes the frozen submodules from
  the federated state, so only trainable `policy_*` params travel between
  agent and server. The reference never changes, so the `ref_logprob`
  values `source()` computes are consistent every round.
- **Server callback wiring for ref weights**: `prepare()` stashes
  `ref_params` in `InterState`, `finalize()` re-attaches them to the
  averaged policy. Same pattern as DPO/DRPO.
- **Synthetic dataset** — play mode produces 200 synthetic preferences
  per agent with a 70/30 desirable/undesirable split, so the federation
  total is meaningfully imbalanced and `lambda_U` settles around 2.33.

## Architecture

**Policy + Reference** — flat layers (TorchScript-friendly):

```
[prompt; completion] [B,16] -> Linear(16,16) -> ReLU -> Linear(16,1) -> score [B]
                                ^ policy_fc1            ^ policy_fc2     (trainable)

[prompt; completion] [B,16] -> Linear(16,16) -> ReLU -> Linear(16,1) -> score [B]
                                ^ ref_fc1               ^ ref_fc2        (frozen)
```

**Federated lambda flow**:

```
iter N:
  prepare()      # server reads count_d/count_u from prior iter,
                 # writes new lambda_U into agent state, resets counts.
  agent runs
    source()     # scores records against the frozen reference, returns
                 #   ref_logprob; accumulates count_d += label.sum(),
                 #   count_u += (1-label).sum().
    forward+loss # uses self.lambda_d / self.lambda_u for asymmetric
                 #   weighting, plus rolled z_0 and data['ref_logprob'].
  aggregate()    # SUM over count_d/count_u, MEAN over everything else.
  finalize()     # re-attach frozen ref_*.

iter N+1: prepare() now has accumulated counts -> broadcasts new lambda_U.
```

## Synthetic Distribution

Each record produced by play mode is:
- `prompt` — 8-dim Gaussian sample
- `completion` — `prompt + 0.1 * noise` (aligned, label=1) with probability
  0.7, or `-prompt + 0.1 * noise` (anti-aligned, label=0) with probability 0.3
- `label` — 1 (desirable) or 0 (undesirable)

A learnable scorer converges toward "completion scores higher when its
dot product with the prompt is positive" — same trivial preference signal
as DPO, but unpaired and class-imbalanced so the federated `lambda_U`
broadcast becomes visible (settles around 280/120 ≈ 2.33 across the
two agents).

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `population` | `/` | Matches any agent |
| `cardinality` | 2 | Two agents per round |
| `iterations` | 3 | Three federated rounds — exercises the lambda broadcast (iter 1: defaults; iter 2+: federated counts) |
| `flow` | `Flow.Train` | Standard train flow |
| `optimizer` | Adam (lr=1e-3) | `weight_decay=0` so the bookkeeping count_*/lambda_* parameters don't drift |
| `local_epochs` | 2 | Two passes over the agent batch |
| `batch_size` | 32 | Large enough for the rolled-batch `z_0` mean to be meaningful |
| `beta` | 0.1 | KTO temperature |
| `lambda_D` (initial) | 1.0 | Balanced default; updated by federation each round |
| `lambda_U` (initial) | 1.0 | Balanced default; updated by federation each round |

**`batch_size` warning**: with `batch_size=1`, `torch.roll(completion,
shifts=1, dims=0)` returns the input unchanged, so `z_0` collapses to 0
and the loss reduces to a one-armed sigmoid. Keep `batch_size` ≥ 4 in
practice.

## Running

```bash
# Local eager test (no TorchScript compile)
ifed task play .

# Full simulation with hive agents (compiles plan, runs Temporal workflow)
ifed task run . --server simulation
```

## Expected Output

`ifed task play .` runs the `init -> prepare -> federate -> aggregate
-> finalize` cycle. The federated counts accumulated in `source()` are
summed by `aggregate()`, and the next `prepare()` broadcasts the new
`lambda_U`:

```
init() => round=0, params=12 tensors, lambda_D=1.000, lambda_U=1.000
prepare() iter 1 => lambda_D=1.000, lambda_U=1.000
agent 1: source() => count_d=~140, count_u=~60, ref_logprob computed
agent 2: source() => count_d=~140, count_u=~60, ref_logprob computed
aggregate() => federation count_d=~280, count_u=~120 (SUM, not MEAN)
finalize() => round=1, total params=12
prepare() iter 2 => lambda_D=1.000, lambda_U=~2.33 (federated count broadcast)
OK — ref_* weights unchanged after federated round
```

After `ifed task run .` the policy weights converge slightly each round
while `ref_fc*` stays bit-identical. The asymmetric lambda from
iteration 2 onward up-weights the rare-class (undesirable) loss term so
the policy learns from the minority class with proportionally more
signal.

## Extending

For a real KTO workflow:
- Replace the synthetic data in the `__main__` block with a loader for your
  `(prompt, completion, label)` dataset (e.g. AlpacaEval-style binary
  feedback, thumbs-up/thumbs-down logs).
- Initialize `ref_fc1` / `ref_fc2` from a real pretrained checkpoint
  instead of the small `ref_fc*.pt` weights shipped here.
- Tune the lambda heuristic. The paper recommends keeping
  `lambda_D * n_D / (lambda_U * n_U)` in [1, 4/3]. The `prepare()` body
  currently uses the simplest `lambda_U = n_D / n_U`; clamp or scale
  if you need tighter bounds.
- Swap the linear scorer for a transformer-style policy/ref pair (still
  flat at the top level — see
  [pitfalls](../../docs/tasks/pytorch/pitfalls.md) on TorchScript
  limitations).

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — computing frozen-reference log-probs in `source()`.
- [Server callbacks](../../docs/tasks/pytorch/server-callbacks.md#threading-frozen-weights-through-interstate) — threading frozen weights through `InterState`.
- [pytorch-dpo](../pytorch-dpo/) — paired DPO counterpart.
- [pytorch-drpo](../pytorch-drpo/) — KL-penalty RL counterpart.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md) — flat-layers requirement.
