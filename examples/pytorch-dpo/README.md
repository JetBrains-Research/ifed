# DPO — Direct Preference Optimization

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / DPO — Direct Preference Optimization

Federated DPO example. Two agents each read `(prompt, chosen, rejected)`
preference triples from a `Preference` dataset, train a policy scorer to
prefer `chosen` over `rejected` *relative to a frozen reference policy*,
and the server averages their policy weights each round via FedAvg. The
reference policy is held fixed across all rounds.

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **DPO log-sigmoid objective**:
  `-log sigma(beta * (log pi_theta(c|p)/pi_theta(r|p) - log pi_ref(c|p)/pi_ref(r|p)))` —
  no reward model required.
- **Frozen reference policy**: the `ref_fc1` / `ref_fc2` layers are loaded
  in `__init__` with `requires_grad_(False)`. IFED auto-excludes frozen
  submodules from the federated state, so agents only upload trainable
  `policy_*` weights — the reference never travels in the aggregation path.
- **Auxiliary tensors from `source()`**: the reference log-probs
  (`ref_chosen_logprob`, `ref_rejected_logprob`) are computed inside
  `source()` under the frozen reference and returned as extra keys in the
  data dict. `loss()` reads them back. Because the reference is frozen, its
  log-probs are stable across the round.
- **Server callback wiring for ref weights**: `prepare()` stashes
  `ref_params` in `InterState`, `finalize()` re-attaches them to the
  averaged policy. The reference is preserved verbatim across the federated
  round-trip even though aggregation only ever sees policy weights.

## How `source()` supplies the reference log-probs

`source(self, pref: Preference) -> Dict[str, torch.Tensor]` runs once per
round, in `eval()` mode under `no_grad`. It reads the preference triple and
scores `chosen` / `rejected` under the frozen reference, then returns:

```python
def source(self, pref: Preference) -> Dict[str, torch.Tensor]:
    prompt   = pref.prompt.tensor()
    chosen   = pref.chosen.tensor()
    rejected = pref.rejected.tensor()
    dev      = self.policy_fc1.weight.device
    ref_chosen   = self._ref_score(prompt.to(dev), chosen.to(dev))
    ref_rejected = self._ref_score(prompt.to(dev), rejected.to(dev))
    return {
        "prompt": prompt,
        "chosen": chosen,
        "rejected": rejected,
        "ref_chosen_logprob": ref_chosen.cpu(),
        "ref_rejected_logprob": ref_rejected.cpu(),
    }
```

`forward()` scores the chosen response under the *current* policy, and
`loss(self, output, data)` scores the rejected response, then combines the
policy log-ratio with the reference log-ratio from `data['ref_*_logprob']`.
The reference values are constant because the reference is frozen, so the
DPO baseline does not drift while the policy trains.

## Architecture

**Policy + Reference** — flat layers (TorchScript-friendly):

```
[prompt; response] [B,16] -> Linear(16,16) -> ReLU -> Linear(16,1) -> score [B]
                              ^ policy_fc1            ^ policy_fc2     (trainable)

[prompt; response] [B,16] -> Linear(16,16) -> ReLU -> Linear(16,1) -> score [B]
                              ^ ref_fc1               ^ ref_fc2        (frozen)
```

## Preference Signal

Each `Preference` row holds three 8-dim vectors:
- `prompt` — Gaussian sample
- `chosen` — `prompt + 0.1 * noise` (aligned with prompt)
- `rejected` — `-prompt + 0.1 * noise` (anti-aligned)

A learnable scorer converges toward "chosen scores higher when its dot
product with the prompt is positive" — a trivial but non-randomly-satisfied
preference. The local smoke test (play mode) builds 64 such rows per agent in
memory via `make_prefs()`.

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `population` | `/hive` | Restricts to local agent-hive agents |
| `cardinality` | 2 | Two agents per round |
| `iterations` | 3 | Three federated rounds |
| `optimizer` | AdamW (lr=1e-3) | Standard DPO optimizer |
| `local_epochs` | 2 | Two passes over the agent batch |
| `batch_size` | 32 | Set in `super().__init__` |
| `beta` | 0.1 | DPO temperature |

## Running

```bash
# Local eager test (no TorchScript compile)
ifed task play .

# Full simulation with hive agents (compiles plan, runs Temporal workflow)
ifed task run . --server simulation
```

## Expected Output

`ifed task play .` runs the full `init -> prepare -> federate -> aggregate
-> finalize` cycle on two in-memory agent datasets. Only the policy weights
(`policy_fc1.*`, `policy_fc2.*`) change across rounds — the `ref_fc1.*` /
`ref_fc2.*` weights stay at their `init()` values, because they are excluded
from the federated state and re-attached verbatim in `finalize()`.

For a multi-round `ifed task run .`, the loss should decrease as the policy
learns to prefer aligned responses.

## Extending

For a real DPO workflow:
- Point the `Preference` dataset at your own `(prompt, chosen, rejected)`
  data (e.g. UltraFeedback, Anthropic HH) instead of the synthetic rows.
- Initialize `ref_fc1` / `ref_fc2` from a pretrained checkpoint in
  `__init__` instead of leaving them at random.
- Swap the linear scorer for a transformer-style policy/ref pair (still
  flat at the top level — see [pitfalls](../../docs/tasks/pytorch/pitfalls.md)
  on TorchScript limitations).

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — frozen reference + auxiliary tensors from `source()`.
- [Server callbacks](../../docs/tasks/pytorch/server-callbacks.md#threading-frozen-weights-through-interstate) — threading frozen weights through `InterState`.
- [pytorch-drpo](../pytorch-drpo/) — DRPO counterpart.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md) — flat-layers requirement.
