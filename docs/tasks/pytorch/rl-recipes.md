# RL recipes

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / RL recipes

Reinforcement-learning plans need a per-record auxiliary tensor — advantages, reference log-probs — that depends on the **current** model state but is consumed by `loss()` on every batch. In IFED you compute these in `source()` and return them as extra keys in the training dict.

## Why `source()` is the right place

`source()` runs **once per round**, before training, under `torch.no_grad()` in `model.eval()` mode, over the agent's **full** local dataset. That is exactly the contract an RL "preprocess" step wants:

1. Compute advantages / reference log-probs / old values under the pre-update weights.
2. Return them alongside the raw inputs in the `Dict[str, Tensor]`.
3. The dict is sliced batch-by-batch in sync with the data and handed to `forward()` and `loss()`.

The auxiliary tensors are just extra keys in the dict `source()` returns — `loss()` reads them from the batch alongside the raw inputs.

## PPO recipe

```python
import torch
import torch.nn as nn
from typing import Dict
from ifed import Dataset, Float, Integer, FederatedModel, Flow, Optimizer

class Experience(Dataset):
  obs = Float(4)
  action = Integer()
  reward = Float()
  old_log_prob = Float()

class PPOModel(FederatedModel):
  def __init__(self):
    super().__init__(
      flow=Flow.Train(optimizer=Optimizer.Adam(lr=3e-3), local_epochs=3),
      batch_size=16,
    )
    self.clip_eps: float = 0.2
    self.value_coef: float = 0.5
    self.shared = nn.Linear(4, 32)
    self.actor = nn.Linear(32, 2)
    self.critic = nn.Linear(32, 1)

  def source(self, exp: Experience) -> Dict[str, torch.Tensor]:
    obs = exp.obs.tensor()
    reward = exp.reward.tensor()
    # Baseline + advantage under the pre-update policy (source runs under no_grad).
    h = torch.relu(self.shared(obs))
    old_value = self.critic(h).squeeze(-1)
    advantage = reward - old_value
    return {
      "obs": obs,
      "action": exp.action.tensor(),
      "reward": reward,
      "old_log_prob": exp.old_log_prob.tensor(),
      "advantage": advantage,
      "old_value": old_value,
    }

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    h = torch.relu(self.shared(data["obs"]))
    return torch.cat([self.actor(h), self.critic(h)], dim=-1)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    action_logits = output[:, :2]
    value = output[:, 2]
    log_probs = torch.nn.functional.log_softmax(action_logits, dim=-1)
    new_log_prob = log_probs.gather(1, data["action"].long().unsqueeze(1)).squeeze(1)
    ratio = torch.exp(new_log_prob - data["old_log_prob"])
    adv = data["advantage"]
    unclipped = ratio * adv
    clipped = torch.clamp(ratio, 1.0 - self.clip_eps, 1.0 + self.clip_eps) * adv
    policy_loss = -torch.min(unclipped, clipped).mean()
    value_loss = torch.nn.functional.mse_loss(value, data["reward"])
    return policy_loss + self.value_coef * value_loss
```

`advantage` and `old_value` are computed under the pre-update weights in `source()`, exactly once, then sliced per batch like any other field.

## DPO / DRPO / KTO recipe (frozen reference)

For RLHF-style fine-tuning, the auxiliary tensor (reference log-probs) is produced by a **frozen** reference policy. Bake the reference weights into the artifact and freeze them; IFED auto-excludes frozen params from the federated state.

```python
class DPOModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.AdamW(lr=1e-3), local_epochs=2), batch_size=32)
    self.beta: float = 0.1
    self.policy_fc1 = nn.Linear(16, 16)
    self.policy_fc2 = nn.Linear(16, 1)
    # Frozen reference: loaded in __init__, baked into the compiled artifact.
    self.ref_fc1 = nn.Linear(16, 16)
    self.ref_fc2 = nn.Linear(16, 1)
    self.ref_fc1.load_state_dict(torch.load("ref_fc1.pt", weights_only=True))
    self.ref_fc2.load_state_dict(torch.load("ref_fc2.pt", weights_only=True))
    for p in self.ref_fc1.parameters():
      p.requires_grad_(False)
    for p in self.ref_fc2.parameters():
      p.requires_grad_(False)

  def source(self, pref: Preference) -> Dict[str, torch.Tensor]:
    prompt = pref.prompt.tensor()
    chosen = pref.chosen.tensor()
    rejected = pref.rejected.tensor()
    return {
      "prompt": prompt,
      "chosen": chosen,
      "rejected": rejected,
      # Reference scores under the frozen ref policy.
      "ref_chosen_logprob": self._ref_score(prompt, chosen),
      "ref_rejected_logprob": self._ref_score(prompt, rejected),
    }

  def _ref_score(self, prompt: torch.Tensor, completion: torch.Tensor) -> torch.Tensor:
    h = torch.relu(self.ref_fc1(torch.cat([prompt, completion], dim=-1)))
    return self.ref_fc2(h).squeeze(-1)
```

```python
def init(dir: Optional[Path]) -> ServerState:
  # init no longer receives the model; instantiate it to read the initial weights.
  model = DPOModel()
  policy = {k: v for k, v in model.state_dict().items()
            if not (k.startswith("ref_fc1.") or k.startswith("ref_fc2."))}
  return ServerState(model_params=policy, round=0)
```

Three essentials:

1. **Bake the ref weights into the artifact** with `torch.load("ref_*.pt", weights_only=True)` inside `__init__`. The ref never enters `ServerState` or any iteration's wire format. `init` no longer receives the model — instantiate the model class inside `init(dir)` to read its initial weights and seed `ServerState` from `state_dict()`. See [external weights](external-weights.md).
2. **Freeze reference layers** with `requires_grad_(False)`. Frozen params are excluded from the federated state — agents only upload trainable params.
3. **Compute reference scores in `source()`.** Since the ref is frozen, the scores are stable; `source()` recomputes them each round (there is no cross-round cache).

## Multi-dataset `source()`

`source()` can consume multiple datasets, just like a single one:

```python
def source(self, traj: Trajectory, aux: Baseline) -> Dict[str, torch.Tensor]: ...
```

The two datasets arrive independently — IFED does not pair their rows. Join them on a key (`traj.join(aux, on="id", how="inner")`), or combine index-wise only if you can guarantee `Baseline[i]` already corresponds to `Trajectory[i]`. See [pitfalls](pitfalls.md#multi-dataset-alignment).

## See also

- [Model](model.md) — `source()` semantics and the agent training loop.
- [Transforming data in `source()`](virtual-datasets.md) — building auxiliary tensors.
- [External weights](external-weights.md) — baking frozen reference weights into the artifact.
- [Federate config](federate-config.md) — frozen-parameter auto-detection.
- [Pitfalls](pitfalls.md) — flat layers, batch alignment.
