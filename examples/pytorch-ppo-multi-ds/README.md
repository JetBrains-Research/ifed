# PPO with Auxiliary Baseline — Multi-Dataset `preprocess()`

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / PPO with Auxiliary Baseline — Multi-Dataset `preprocess()`

Federated PPO example showing **`preprocess()` consuming multiple
datasets**. The trajectory rollout (`Trajectory`) carries the actor /
critic targets, and a separate auxiliary dataset (`Baseline`) carries
precomputed per-step value estimates plus return estimates. Both are
fed into a single `preprocess()` pass, which folds them together into
the per-record context used by `loss()`.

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

- **Multi-dataset `preprocess()`** — the model declares
  `preprocess(self, traj: Trajectory, aux: Baseline) -> PPOContext`. The
  compiler emits `preprocess_params: ["Trajectory", "Baseline"]` in
  `config.json` and the C++ training loop slices BOTH datasets by the
  same per-batch index tensor, keeping `traj[i]` and `aux[i]` aligned.
- **Asymmetric dataset usage** — `forward()` and `loss()` only consume
  `Trajectory`; `Baseline` is used purely as a `preprocess()` input.
  The compiler still registers `Baseline` in the dataset section of
  `config.json` because it is referenced by `preprocess()`.
- **Generator builders for both datasets** — each agent synthesizes its
  own `Trajectory` AND `Baseline` rolls on the fly (`make()`), so no
  physical files are required.
- **Standard FedAvg** — the same aggregation pattern as the
  single-dataset PPO example.

## Why split the baseline out of the trajectory?

In real RL pipelines the value baseline often comes from a different
source than the trajectory rollout: a separate critic network, a moving
average target, or a simulation oracle. Decoupling the baseline from
the trajectory rollout lets you regenerate or backfill one without
touching the other — and exposes the multi-dataset `preprocess()` plumbing.

## Multi-Dataset Alignment (Same-N Constraint)

When `preprocess()` (or `forward()` / `loss()`) reads multiple
datasets, the training loop:

1. Loads every referenced dataset on the agent.
2. Computes `min_records = min(N_traj, N_baseline, ...)` across them.
3. Truncates each dataset to `min_records` rows (with a stderr warning
   on the rows it drops).
4. Slices each dataset by the **same per-batch index tensor**, so the
   i-th `Trajectory` row is paired with the i-th `Baseline` row.

In this example both generators emit exactly 64 records, so no
truncation happens. If you swap one for a real-world dataset, make sure
the row order in the auxiliary file matches the trajectory order, or
the alignment will be meaningless even though training will run.

## Plan Highlights

```python
class Trajectory(Dataset):
  obs = field(float, size=4)
  action = field(int)
  reward = field(float)
  old_log_prob = field(float)
  ...

class Baseline(Dataset):
  state_value = field(float)
  return_estimate = field(float)
  ...

@context
class PPOContext:
  advantage: torch.Tensor
  old_value: torch.Tensor


class PPOModel(nn.Module):
  # NOTE: preprocess() is declared BEFORE forward() per project convention.
  def preprocess(self, traj: Trajectory, aux: Baseline) -> PPOContext:
    advantage = aux.return_estimate - aux.state_value
    old_value = aux.state_value
    return PPOContext(advantage=advantage, old_value=old_value)

  def forward(self, data: Trajectory) -> torch.Tensor: ...
  def loss(self, output: torch.Tensor, ctx: PPOContext, data: Trajectory) -> torch.Tensor: ...
```

The compiler inspects the type annotations on each method:

- `preprocess` declares two `Dataset`-typed parameters → both names go
  into `preprocess_params`.
- `forward` declares one (`Trajectory`) → that goes into `forward_params`.
- `loss` declares one (`Trajectory`) plus the `@context PPOContext` →
  that goes into `loss_params` (with the context wired through
  `has_context: true`).

## Why `preprocess_cache=False`

Each round generates fresh `Baseline` rolls (the `counter` state on the
generator resets between iterations), so caching the preprocess output
across rounds would feed stale advantages into subsequent rounds. Set
`preprocess_cache=True` only when the upstream context is genuinely
constant across iterations (e.g. a frozen reference model in DPO/DRPO).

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
| Generator limit | 64 records / dataset / agent | Controlled by `counter` state |

## Running

```bash
# Local smoke test (eager mode, no TorchScript compile)
ifed task test .

# Full simulation with hive agents (compiles plan, runs Temporal workflow)
ifed task run .
```

## Extending

For a production-grade multi-dataset setup:

- Replace the generator builders with real datasets — the trajectory
  source could be an experience replay buffer dumped to safetensors,
  and the baseline source could be the output of a separately-trained
  critic.
- Compute the advantage with proper Generalized Advantage Estimation
  (GAE) — you need both `state_value[t]` and `state_value[t+1]` plus
  the reward to do this. Either pre-aggregate them into the `Baseline`
  dataset (one row per timestep, with both values), or split them into
  three datasets (`Trajectory`, `BaselineCurrent`, `BaselineNext`) and
  pass all three to `preprocess()`.
- Add a clipped value-loss term inside `loss()` using `ctx.old_value`
  for stability.

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — multi-dataset `preprocess()`.
- [pytorch-ppo](../pytorch-ppo/) — single-dataset PPO.
- [pytorch-multi-dataset](../pytorch-multi-dataset/) — supervised multi-dataset.
