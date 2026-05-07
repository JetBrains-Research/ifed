# DPO — Direct Preference Optimization

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / DPO — Direct Preference Optimization

Federated DPO example. Two agents each synthesize their own batch of
`(prompt, chosen, rejected)` preference triples, train a policy scorer
to prefer `chosen` over `rejected` *relative to a frozen reference
policy*, and the server averages their policy weights each round via
FedAvg. The reference policy is held fixed across all iterations.

## Setup

Run `ifed task init .` to install the IFED PyTorch environment from your default
server (prod). Use `ifed task init . --server stgn` to target staging instead.

The tool installs a server-defined set of allowed PyTorch packages into a shared
venv at `~/.ifed/pytorch/venv`. Your `<task>/.venv` is a symlink to it for IDE
auto-detection. Switching between prod and stgn re-initializes the shared venv.

`pyproject.toml` exists only for IDE auto-detection. Dependencies are managed
by the tool via the server's catalog — do not add a `[project.dependencies]`
section here.

## What This Demonstrates

- **DPO log-sigmoid objective**:
  `-log sigma(beta * (log pi_theta(c|p)/pi_theta(r|p) - log pi_ref(c|p)/pi_ref(r|p)))` —
  no reward model required.
- **Frozen reference policy**: `ref_fc1` / `ref_fc2` layers have
  `requires_grad_(False)`. `compile_plan.py` auto-detects this and emits
  `exclude_param_prefixes=["ref_fc1.", "ref_fc2."]` in `config.json`.
  Agents never upload `ref_*` weights — the C++ training loop filters
  them out at save time.
- **`preprocess_cache=True`**: the per-record reference log-probs
  (`ref_chosen_logprob`, `ref_rejected_logprob`) are computed once on
  the agent and cached on disk across iterations. Safe because the ref
  is truly frozen for the lifetime of the task.
- **Server callback wiring for ref weights**: `prepare()` stashes
  `ref_params` in `InterState`, `finalize()` re-attaches them to the
  averaged policy. This guarantees the ref is preserved verbatim across
  the federated round-trip even though aggregation only sees policy
  weights.
- **Generator dataset**: each agent produces 200 synthetic preference
  triples on-the-fly via `Preference.make()` — no physical dataset
  needed.

## Why `preprocess_cache=True` is safe here

Caching is only safe when the preprocess inputs (the `ref_*` weights)
don't change across iterations. DPO holds the reference fixed by
construction — the server never updates `ref_*` (`finalize()`
re-attaches the original ref params to the averaged policy each round).
Cf. PPO, where the value baseline depends on the *current* shared/critic
weights and `preprocess_cache=False` is mandatory.

## Architecture

**Policy + Reference** — flat layers (TorchScript-friendly):

```
[prompt; response] [B,16] -> Linear(16,16) -> ReLU -> Linear(16,1) -> score [B]
                              ^ policy_fc1            ^ policy_fc2     (trainable)

[prompt; response] [B,16] -> Linear(16,16) -> ReLU -> Linear(16,1) -> score [B]
                              ^ ref_fc1               ^ ref_fc2        (frozen)
```

## Synthetic Preference Signal

Each `Preference.make()` call produces:
- `prompt` — 8-dim Gaussian sample
- `chosen` — `prompt + 0.1 * noise` (aligned with prompt)
- `rejected` — `-prompt + 0.1 * noise` (anti-aligned)

A learnable scorer converges toward "chosen scores higher when its dot
product with the prompt is positive" — a trivial but non-randomly-
satisfied preference.

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `population` | `/hive` | Restricts to local agent-hive agents |
| `cardinality` | 2 | Two agents per round |
| `iterations` | 3 | Three federated rounds — exercises the cache path |
| `optimizer` | AdamW (lr=1e-3) | Standard DPO optimizer |
| `local_epochs` | 2 | Two passes over the agent batch |
| `batch_size` | 32 | ~7 batches per epoch on 200 samples |
| `beta` | 0.1 | DPO temperature |
| `preprocess_cache` | true | Ref is frozen — safe to cache |
| Generator limit | 200 triples / agent | Controlled by `counter` state |

## Running

```bash
# Local smoke test (eager mode, no TorchScript compile)
ifed task test .

# Full simulation with hive agents (compiles plan, runs Temporal workflow)
ifed task run .
```

## Expected Output

`ifed task test .` prints the full `init -> prepare -> federate ->
aggregate -> finalize` cycle. After running, only the policy weights
(`policy_fc1.*`, `policy_fc2.*`) change — the `ref_fc1.*` / `ref_fc2.*`
weights remain at their `init()` values. The `test()` function asserts
this invariant explicitly.

For a multi-iteration `ifed task run .`, the loss should decrease across
rounds as the policy learns to prefer aligned responses; the
`preprocess_cache=True` setting means the reference log-probs are
materialized once on each agent's disk and reused on subsequent rounds.

## Extending

For a real DPO workflow:
- Replace `Preference.make()` with a loader for your `(prompt, chosen,
  rejected)` dataset (e.g. UltraFeedback, Anthropic HH).
- Initialize `ref_fc1` / `ref_fc2` from a pretrained checkpoint inside
  `init()` instead of leaving them at random.
- Swap the linear scorer for a transformer-style policy/ref pair (still
  flat at the top level — see [pitfalls](../../docs/tasks/pytorch/pitfalls.md)
  on TorchScript limitations).

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — frozen reference + `preprocess_cache=True`.
- [Server callbacks](../../docs/tasks/pytorch/server-callbacks.md#threading-frozen-weights-through-interstate) — threading frozen weights through `InterState`.
- [pytorch-drpo](../pytorch-drpo/) — DRPO counterpart.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md) — flat-layers requirement.
