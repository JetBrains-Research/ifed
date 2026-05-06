# DRPO — Direct Reward Policy Optimization

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / DRPO — Direct Reward Policy Optimization

Federated DRPO example. Two agents each synthesize their own rollout of
`(state, action, reward)` experiences, train a linear policy with the
reward-weighted gradient + a KL-divergence penalty against a frozen
reference policy, and the server averages their policy weights each
round via FedAvg. The reference policy is held fixed across all
iterations.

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

- **Reward-weighted gradient + KL penalty**:
  `-mean(log pi_theta(a|s) * r) + kl_coeff * mean(log pi_theta - log pi_ref)`
  — simpler than PPO (no clipped surrogate, no value baseline) but with
  RLHF-style regularization toward the reference.
- **Frozen reference model**: `ref_model = nn.Linear(...)` has
  `requires_grad_(False)`. `compile_plan.py` auto-detects this and emits
  `exclude_param_prefixes=["ref_model."]` in `config.json`. Agents never
  upload `ref_model.*` weights — the C++ training loop filters them
  out at save time.
- **`preprocess_cache=True`**: the per-record reference log-prob
  (`ref_log_prob`) is computed once on the agent and cached on disk
  across iterations. Safe because the ref is truly frozen for the
  lifetime of the task.
- **Server callback wiring for ref weights**: `prepare()` stashes
  `ref_params` in `InterState`, `finalize()` re-attaches them to the
  averaged policy. This guarantees the ref is preserved verbatim across
  the federated round-trip even though aggregation only sees policy
  weights.
- **Generator dataset**: each agent produces 200 synthetic experiences
  on-the-fly via `RLExperience.make()` — no physical dataset needed.

## Why `preprocess_cache=True` is safe here

Caching is only safe when the preprocess inputs (the `ref_model.*`
weights) don't change across iterations. DRPO holds the reference fixed
by construction — the server never updates `ref_model.*` (`finalize()`
re-attaches the original ref params to the averaged policy each round).
Cf. PPO, where the value baseline depends on the *current* shared/critic
weights and `preprocess_cache=False` is mandatory.

## Architecture

**Policy + Reference** — both single linear layers:

```
obs [B,4] -> Linear(4,2) -> logits [B,2]   (policy, trainable)
obs [B,4] -> Linear(4,2) -> logits [B,2]   (ref_model, frozen)
```

## Synthetic Environment

Each `RLExperience.make()` call produces:
- `obs` — 4-dim Gaussian sample
- `action` — uniform over {0, 1}
- `reward` — `+1` if action matches `sign(sum(obs))`, else `-1`

A learnable policy converges toward "always take action matching
sign(sum(obs))" — a trivial but non-randomly-satisfied policy.

The field is named `obs` rather than `state` because `state(...)` from
`ifed` is also the name of the generator-state descriptor (used for the
`counter` that bounds the stream); a class-body binding named `state`
would shadow it during class definition.

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `population` | `/hive` | Restricts to local agent-hive agents |
| `cardinality` | 2 | Two agents per round |
| `iterations` | 3 | Three federated rounds — exercises the cache path |
| `optimizer` | Adam (lr=3e-3) | Standard policy-gradient optimizer |
| `local_epochs` | 2 | Two passes over the agent batch |
| `batch_size` | 32 | ~7 batches per epoch on 200 samples |
| `kl_coeff` | 0.01 | KL penalty weight against ref_model |
| `preprocess_cache` | true | Ref is frozen — safe to cache |
| Generator limit | 200 experiences / agent | Controlled by `counter` state |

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
(`policy.*`) change — the `ref_model.*` weights remain at their
`init()` values. The `test()` function asserts this invariant
explicitly.

For a multi-iteration `ifed task run .`, the policy should learn to
prefer reward-positive actions while staying close to the reference,
and the `preprocess_cache=True` setting means the reference log-probs
are materialized once on each agent's disk and reused on subsequent
rounds.

## Extending

For a real DRPO workflow:
- Replace `RLExperience.make()` with a loop that steps a real Gym /
  Atari / custom environment and stores transitions.
- Initialize `ref_model` from a pretrained checkpoint inside `init()`
  instead of leaving it at random.
- Tune `kl_coeff` — too high and the policy stays glued to the ref;
  too low and the reward-weighted gradient can drift far from useful
  behavior.
- Swap `nn.Linear(4, 2)` for a deeper MLP — keep the policy / ref_model
  layers flat at the top level (no nested submodules) to satisfy the
  TorchScript compiler. See [pitfalls](../../docs/tasks/pytorch/pitfalls.md)
  on TorchScript limitations.

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — frozen reference + `preprocess_cache=True`.
- [Server callbacks](../../docs/tasks/pytorch/server-callbacks.md#threading-frozen-weights-through-interstate) — threading frozen weights through `InterState`.
- [pytorch-dpo](../pytorch-dpo/) — DPO counterpart.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md) — flat-layers requirement.
