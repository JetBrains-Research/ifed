# PPO — Proximal Policy Optimization

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / PPO — Proximal Policy Optimization

Federated PPO example. Two agents each synthesize their own rollout of
experiences, train locally with a clipped surrogate objective + value
baseline, and the server averages their weights each round via FedAvg.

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

- **RL plan with `preprocess()`**: the model computes `(advantage,
  old_value)` once per iteration under `no_grad` via the frozen
  pre-update weights, then the 3-argument `loss(output, ctx, data)`
  consumes this context.
- **`@context` class**: `PPOContext` carries per-record tensors that
  survive the TorchScript boundary (serialized as `Dict[str, Tensor]`).
- **Generator dataset**: each agent produces 64 synthetic experiences
  on-the-fly via `Experience.make()` — no physical dataset required.
- **Packed forward output**: a single `[batch, 3]` tensor encodes both
  actor logits (columns 0..1) and the critic value (column 2), avoiding
  TorchScript NamedTuple plumbing.
- **FedAvg aggregation**: full `state_dict()` averaged across agents.

## Why `preprocess_cache=False`

PPO's value baseline depends on the CURRENT model weights, which the
server updates every iteration. Caching preprocess output across
iterations would feed stale baselines to subsequent rounds, breaking the
on-policy guarantee. Set `preprocess_cache=True` only when the context
provider (e.g., a frozen reference model in DPO/DRPO) is truly constant.

## Architecture

**Model** — shared trunk + actor head + critic head:
```
state [B,4] -> Linear(4,32) -> ReLU -> shared [B,32]
                                           ├── actor  -> Linear(32,2) -> logits [B,2]
                                           └── critic -> Linear(32,1) -> value  [B,1]
                                     concat(logits, value, dim=-1) -> output [B,3]
```

## Synthetic Environment

Each `Experience.make()` call produces:
- `state` — 4-dim Gaussian sample
- `action` — uniform over {0, 1}
- `reward` — `+1` if action matches `sign(sum(state))`, else `-1`
- `old_log_prob` — `log(0.5) ≈ -0.693` (behavior policy is uniform)

A learnable policy will converge toward "always take action matching
sign(sum(state))" — a trivial but non-trivial-to-randomly-sample policy.

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `population` | `/hive` | Restricts to local agent-hive agents |
| `cardinality` | 2 | Two agents per round |
| `iterations` | 3 | Three federated rounds |
| `optimizer` | Adam (lr=3e-3) | Standard PPO optimizer |
| `local_epochs` | 3 | Multiple passes over the collected batch |
| `batch_size` | 16 | ~4 batches per epoch on 64 samples |
| `clip_eps` | 0.2 | Standard PPO clip range |
| `value_coef` | 0.5 | Weight on value loss term |
| Generator limit | 64 experiences / agent | Controlled by `counter` state |

## Running

```bash
# Local smoke test (eager mode, no TorchScript compile)
ifed task test .

# Full simulation with hive agents (compiles plan, runs Temporal workflow)
ifed task run .
```

## Extending

For real RL use:
- Replace `Experience.make()` with a loop that steps your actual Gym /
  Atari / custom environment.
- Replace the simplified advantage `r - V(s)` with a proper GAE
  computation (see `preprocess()` in `plan.py`).
- Increase `local_epochs` to ~4-10 and `batch_size` to at least 64 for
  more stable updates.

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — `preprocess()` + `@context` pattern.
- [Federate config](../../docs/tasks/pytorch/federate-config.md) — `preprocess_cache=False`.
- [pytorch-ppo-multi-ds](../pytorch-ppo-multi-ds/) — PPO with multi-dataset preprocess.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md) — flat layers, `state()` shadowing.
