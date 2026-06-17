# Reinforcement learning

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Reinforcement learning

RL plans need a per-record auxiliary tensor — advantages, reference log-probs — that depends on model state but is consumed by `loss()` on every batch. IFED computes these in `source()`, which runs once per round under `torch.no_grad()` over the agent's full local data, and returns them as extra keys in the training dict. For DPO/DRPO/KTO, freezing reference layers with `requires_grad_(False)` is auto-detected: the agent excludes those params from its upload.

## How to use

Compute the auxiliary tensors in `source()` and read them from the batch dict in `loss()`:

```python
class PPOModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=3), batch_size=16)
    self.shared = nn.Linear(4, 32)
    self.actor = nn.Linear(32, 2)
    self.critic = nn.Linear(32, 1)

  def source(self, exp: Experience) -> Dict[str, torch.Tensor]:
    obs = exp.obs.tensor()
    reward = exp.reward.tensor()
    h = torch.relu(self.shared(obs))            # under no_grad: pre-update baseline
    advantage = reward - self.critic(h).squeeze(-1)
    return {"obs": obs, "action": exp.action.tensor(),
            "reward": reward, "old_log_prob": exp.old_log_prob.tensor(),
            "advantage": advantage}

  def loss(self, output, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    ...  # uses data["advantage"], data["old_log_prob"], etc.
```

For frozen-reference methods (DPO/DRPO/KTO), bake the reference weights into the artifact in `__init__` with `torch.load(...)` and freeze them with `requires_grad_(False)`; compute the reference scores in `source()`. There is no cross-round cache — `source()` recomputes every round.

## Reference

- [RL recipes](../tasks/pytorch/rl-recipes.md) — full PPO / DPO / DRPO / KTO patterns built in `source()`.
- [External weights](../tasks/pytorch/external-weights.md) — baking frozen reference weights into `model.pt` via `__init__`.
- [Federate config](../tasks/pytorch/federate-config.md) — frozen-parameter auto-detection.

## See also

- [Multi-dataset](multi-dataset.md) — `source()` accepts multiple datasets for trajectory + baseline.
- [Aggregation](aggregation.md) — RL plans bake frozen reference weights into `model.pt`; the user's `init(dir)` instantiates the model, extracts the policy keys, and `ServerState` carries only those.
- [Transforming data in `source()`](../tasks/pytorch/virtual-datasets.md) — building auxiliary tensors.
