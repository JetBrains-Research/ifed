# PPO with Auxiliary Baseline — Multi-Dataset `source()`

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / PPO with Auxiliary Baseline — Multi-Dataset `source()`

Federated PPO example showing **`source()` consuming multiple
datasets**. The trajectory rollout (`Trajectory`) carries the actor /
critic targets, and a separate auxiliary dataset (`Baseline`) carries
precomputed per-step value estimates. Both are fed into a single
`source()` pass, which folds them together into the per-record tensors
used by `forward()` and `loss()`.

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **Multi-dataset `source()`** — the model declares
  `source(self, trajectory: Trajectory, baseline: Baseline) -> Dict[str, torch.Tensor]`.
  Both datasets are read in one pass; `source()` merges their columns and
  derives extra tensors (`advantage`, `old_value`) from the combination.
- **Asymmetric dataset usage** — `forward()` and `loss()` read only the
  Dict that `source()` returns. The trajectory observations and actions
  flow through to the model; the baseline never reaches `forward()`/`loss()`
  except via the derived `advantage` and `old_value` keys.
- **Synthesized data, no files** — the local play mode generates both
  `Trajectory` and `Baseline` rows in memory and hands them to `play()`,
  so no physical files are required.
- **Standard FedAvg** — the same aggregation pattern as the
  single-dataset PPO example.

## Why split the baseline out of the trajectory?

In real RL pipelines the value baseline often comes from a different
source than the trajectory rollout: a separate critic network, a moving
average target, or a simulation oracle. Decoupling the baseline from
the trajectory rollout lets you regenerate or backfill one without
touching the other — and exposes the multi-dataset `source()` plumbing.

## Multi-Dataset Alignment (Same-N Constraint)

When `source()` reads multiple datasets, the training loop pairs them
row-by-row:

1. Loads every dataset declared as a `source()` parameter on the agent.
2. Computes `min_records = min(N_traj, N_baseline, ...)` across them.
3. Truncates each dataset to `min_records` rows (with a stderr warning
   on the rows it drops).
4. Pairs the i-th `Trajectory` row with the i-th `Baseline` row.

In this example both datasets carry exactly 64 records, so no
truncation happens. If you swap one for a real-world dataset, make sure
the row order in the auxiliary file matches the trajectory order, or
the alignment will be meaningless even though training will run.

## Plan Highlights

```python
class Trajectory(Dataset):
  obs = Float(4)
  action = Integer()
  reward = Float()
  old_log_prob = Float()


class Baseline(Dataset):
  state_value = Float()


class PPOModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=3),
      batch_size=16,
    )
    self.clip_eps = 0.2
    self.value_coef = 0.5
    self.shared = nn.Linear(4, 32)
    self.actor = nn.Linear(32, 2)
    self.critic = nn.Linear(32, 1)

  def source(self, trajectory: Trajectory, baseline: Baseline) -> Dict[str, torch.Tensor]:
    d = trajectory.tensors()
    d.update(baseline.tensors())
    d["advantage"] = d["reward"] - d["state_value"]
    d["old_value"] = d["state_value"]
    return d

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor: ...
  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor: ...
```

`source()` runs once per round on the agent and returns the per-record
tensors that `forward()` and `loss()` consume in batches:

- It declares two `Dataset`-typed parameters, so both `Trajectory` and
  `Baseline` are loaded and paired row-by-row.
- `trajectory.tensors()` / `baseline.tensors()` return each dataset's
  columns as a `Dict[str, torch.Tensor]`; merging them gives one Dict
  keyed by column name.
- Derived tensors (`advantage`, `old_value`) are added as extra keys.
  `loss()` reads them as `data['advantage']` and `data['old_value']`.

When auxiliary RL signals depend on the current weights (for example
reference log-probs or value targets from a critic), compute them inside
`source()` — it runs once per round under `no_grad` in eval mode — and
return them as extra Dict keys for `loss()` to read.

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
| Records per dataset / agent | 64 | Synthesized in the `__main__` block |

## Running

```bash
# Local smoke test (eager mode, no TorchScript compile)
ifed task play .

# Full simulation with hive agents (compiles plan, runs Temporal workflow)
ifed task run . --server simulation
```

## Extending

For a production-grade multi-dataset setup:

- Replace the synthesized rows with real datasets — the trajectory
  source could be an experience replay buffer dumped to safetensors,
  and the baseline source could be the output of a separately-trained
  critic.
- Compute the advantage with proper Generalized Advantage Estimation
  (GAE) — you need both `state_value[t]` and `state_value[t+1]` plus
  the reward to do this. Either pre-aggregate them into the `Baseline`
  dataset (one row per timestep, with both values), or split them into
  three datasets (`Trajectory`, `BaselineCurrent`, `BaselineNext`) and
  pass all three to `source()`.
- Add a clipped value-loss term inside `loss()` using `data['old_value']`
  for stability.

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — multi-dataset `source()`.
- [pytorch-ppo](../pytorch-ppo/) — single-dataset PPO.
- [pytorch-multi-dataset](../pytorch-multi-dataset/) — supervised multi-dataset.
