# PPO — Proximal Policy Optimization

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / PPO — Proximal Policy Optimization

Federated PPO example. Two agents train locally on a rollout of
experiences with a clipped surrogate objective + value baseline, and the
server averages their weights each round via FedAvg.

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **Auxiliary RL tensors in `source()`**: the model computes
  `(advantage, old_value)` once per round inside `source()`. `source()`
  runs under `no_grad` in eval mode with the current weights, so the
  baseline reflects the pre-update policy. These tensors are returned as
  extra keys in the data dict and read back in `loss()`.
- **Two-argument `loss()`**: `loss(output, data)` reads everything it
  needs — including the derived `advantage`, `old_log_prob`, and
  `reward` — straight from `data`.
- **Packed forward output**: a single `[batch, 3]` tensor encodes both
  actor logits (columns 0..1) and the critic value (column 2), avoiding
  TorchScript NamedTuple plumbing.
- **FedAvg aggregation**: full `state_dict()` averaged across agents.

## Architecture

**Model** — shared trunk + actor head + critic head:
```
obs [B,4] -> Linear(4,32) -> ReLU -> shared [B,32]
                                         ├── actor  -> Linear(32,2) -> logits [B,2]
                                         └── critic -> Linear(32,1) -> value  [B,1]
                                   concat(logits, value, dim=-1) -> output [B,3]
```

## Dataset

Each agent reads `Experience` records with four fields:

```python
class Experience(Dataset):
  obs = Float(4)
  action = Integer()
  reward = Float()
  old_log_prob = Float()
```

- `obs` — 4-dim observation vector
- `action` — discrete action in `{0, 1}`
- `reward` — scalar reward for the action
- `old_log_prob` — log-probability of the action under the behavior
  policy (uniform here, so `log(0.5) ≈ -0.693`)

The local smoke test (play mode in `plan.py`) synthesizes 64 experiences
per agent: a Gaussian `obs`, a uniform `action`, and a reward of `+1`
when the action matches `sign(sum(obs))` else `-1`. A learnable policy
converges toward "take the action matching `sign(sum(obs))`".

## Deriving the advantage

`source()` turns each batch of `Experience` records into the data dict
the model trains on, adding the PPO baseline:

```python
def source(self, exp: Experience) -> Dict[str, torch.Tensor]:
  obs = exp.obs.tensor()
  reward = exp.reward.tensor()
  dev = self.shared.weight.device
  h = torch.relu(self.shared(obs.to(dev)))
  old_value = self.critic(h).squeeze(-1)
  advantage = reward - old_value.cpu()
  return {
    "obs": obs,
    "action": exp.action.tensor(),
    "reward": reward,
    "old_log_prob": exp.old_log_prob.tensor(),
    "advantage": advantage,
    "old_value": old_value.cpu(),
  }
```

PPO's value baseline depends on the current model weights, which the
server updates every round. Because `source()` re-runs each round with
the freshly-aggregated weights, the advantage always reflects the
current pre-update policy, preserving the on-policy guarantee.

`loss()` reads the derived tensors back from `data`:

```python
def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  action_logits = output[:, :2]
  value = output[:, 2]
  log_probs = torch.nn.functional.log_softmax(action_logits, dim=-1)
  new_log_prob = log_probs.gather(1, data['action'].long().unsqueeze(1)).squeeze(1)
  ratio = torch.exp(new_log_prob - data['old_log_prob'])
  adv = data['advantage']
  policy_loss = -torch.min(ratio * adv,
                           torch.clamp(ratio, 1.0 - self.clip_eps, 1.0 + self.clip_eps) * adv).mean()
  value_loss = torch.nn.functional.mse_loss(value, data['reward'])
  return policy_loss + self.value_coef * value_loss
```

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

Training config is passed to `super().__init__` in the model:

```python
super().__init__(
  flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=3),
  batch_size=16,
)
```

## Running

```bash
# Local smoke test (eager mode, no TorchScript compile)
ifed task play .

# Full simulation with hive agents (compiles plan, runs Temporal workflow)
ifed task run . --server simulation
```

## Extending

For real RL use:
- Feed real rollouts as `Experience` records instead of the synthetic
  ones synthesized in the `__main__` block.
- Replace the simplified advantage `r - V(s)` with a proper GAE
  computation inside `source()`.
- Increase `local_epochs` to ~4-10 and `batch_size` to at least 64 for
  more stable updates.

## See also

- [RL recipes](../../docs/tasks/pytorch/rl-recipes.md) — computing auxiliary tensors in `source()`.
- [Federate config](../../docs/tasks/pytorch/federate-config.md) — flow, optimizer, and batch size.
- [pytorch-ppo-multi-ds](../pytorch-ppo-multi-ds/) — PPO over multiple datasets.
- [Pitfalls](../../docs/tasks/pytorch/pitfalls.md) — flat layers and TorchScript constraints.
