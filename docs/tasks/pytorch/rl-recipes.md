# RL recipes

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / RL recipes

Reinforcement-learning plans need a per-record auxiliary tensor — advantages, reference log-probs — that depends on the **current** model state but is consumed by `loss()` on every batch. IFED provides this via a `preprocess(...) -> Ctx` method whose return type IS the context class.

## The `preprocess()` pattern

Add a `preprocess(self, data: ...) -> SomeContext` method to your model and declare `SomeContext` as a plain `@dataclass` with all fields typed `torch.Tensor`. The compiler reads the return annotation and treats that class as the context type — there is no marker decorator. At training time:

1. `preprocess()` runs **once** per round under `torch.no_grad()` over the **full** local dataset.
2. The returned context object's tensor fields (each `[N, ...]` rows) are sliced batch-by-batch, in sync with the data, and passed to `loss()`.

```python
from dataclasses import dataclass
from ifed import Dataset, field, state, FederateConfig, Optimizer

@dataclass
class PPOContext:
  advantage: torch.Tensor
  old_value: torch.Tensor
```

The compiler validates that the `preprocess()` return class is a `@dataclass` with all fields typed `torch.Tensor` and rejects any other shape.

## PPO recipe

From [`examples/pytorch-ppo/plan.py`](../../../examples/pytorch-ppo/README.md):

```python
class PPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.clip_eps: float = 0.2
    self.value_coef: float = 0.5
    self.shared = nn.Linear(4, 32)
    self.actor = nn.Linear(32, 2)
    self.critic = nn.Linear(32, 1)

  def preprocess(self, data: Experience) -> PPOContext:
    h = torch.relu(self.shared(data.obs))
    old_value = self.critic(h).squeeze(-1)
    advantage = data.reward - old_value
    return PPOContext(advantage=advantage, old_value=old_value)

  def forward(self, data: Experience) -> torch.Tensor:
    h = torch.relu(self.shared(data.obs))
    return torch.cat([self.actor(h), self.critic(h)], dim=-1)

  def loss(self, output: torch.Tensor, ctx: PPOContext, data: Experience) -> torch.Tensor:
    action_logits = output[:, :2]
    value = output[:, 2]

    log_probs = F.log_softmax(action_logits, dim=-1)
    new_log_prob = log_probs.gather(1, data.action.long().unsqueeze(1)).squeeze(1)
    ratio = torch.exp(new_log_prob - data.old_log_prob)
    unclipped = ratio * ctx.advantage
    clipped = torch.clamp(ratio, 1.0 - self.clip_eps, 1.0 + self.clip_eps) * ctx.advantage
    policy_loss = -torch.min(unclipped, clipped).mean()
    value_loss = F.mse_loss(value, data.reward)
    return policy_loss + self.value_coef * value_loss

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.Adam(lr=3e-3),
      local_epochs=3,
      batch_size=16,
      preprocess_cache=False,   # value baseline depends on current weights
    )
```

Note `preprocess_cache=False` — the value baseline is computed under the **current** policy weights, so caching across iterations would be incorrect.

## DPO / DRPO recipe (frozen reference)

For RLHF-style fine-tuning with a frozen reference policy, the auxiliary tensor (ref log-probs) only depends on **frozen** weights — perfect for caching.

From [`examples/pytorch-dpo/plan.py`](../../../examples/pytorch-dpo/README.md):

```python
from pathlib import Path

class DPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.beta: float = 0.1
    self.policy_fc1 = nn.Linear(16, 16)
    self.policy_fc2 = nn.Linear(16, 1)
    # Frozen reference: loaded directly in __init__ — the values are
    # picked up by torch.jit.script and baked into model.pt.
    self.ref_fc1 = nn.Linear(16, 16)
    self.ref_fc2 = nn.Linear(16, 1)
    self.ref_fc1.load_state_dict(torch.load("ref_fc1.pt", weights_only=True))
    self.ref_fc2.load_state_dict(torch.load("ref_fc2.pt", weights_only=True))
    # Freeze ref_*; compile_plan auto-emits exclude_param_prefixes=["ref_fc1.", "ref_fc2."].
    for p in self.ref_fc1.parameters():
      p.requires_grad_(False)
    for p in self.ref_fc2.parameters():
      p.requires_grad_(False)

  def preprocess(self, data: Preference) -> DPOContext:
    return DPOContext(
      ref_chosen_logprob=self._ref_score(data.prompt, data.chosen),
      ref_rejected_logprob=self._ref_score(data.prompt, data.rejected),
    )

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.AdamW(lr=1e-3),
      local_epochs=2,
      batch_size=32,
      preprocess_cache=True,   # ref weights frozen → safe to cache
    )
```

```python
def init(model: DPOModel) -> ServerState:
  # The runner loads model.pt and passes it here. Filter out the frozen
  # ref keys — the policy weights are what travel through ServerState.
  policy = {k: v for k, v in model.state_dict().items()
            if not (k.startswith("ref_fc1.") or k.startswith("ref_fc2."))}
  return ServerState(model_params=policy, round=0)
```

Three essentials:

1. **Bake the ref weights into the artifact** with `torch.load("ref_*.pt", weights_only=True)` inside `__init__`. `torch.jit.script` captures the loaded values into `model.pt` — the ref never enters `ServerState` or any iteration's wire format. The server-side `init(model)` callback receives the same compiled model and seeds `ServerState` from its `state_dict()`. See [external weights](external-weights.md).
2. **Freeze reference layers** with `requires_grad_(False)`. The compiler detects this from `model.named_parameters()` and emits `exclude_param_prefixes` so the agent only uploads trainable params.
3. **Set `preprocess_cache=True`** so ref log-probs are computed once per agent and cached on disk across iterations.

## KTO recipe (unpaired preferences with batch-rolled `z_0`)

KTO trains on unpaired `(prompt, completion, label)` records using a prospect-theoretic asymmetric loss. The KL anchor `z_0` is estimated batch-wise from rolled mismatched pairs and is detached from the autograd graph.

From [`examples/pytorch-kto/plan.py`](../../../examples/pytorch-kto/README.md):

```python
def loss(self, output: torch.Tensor, ctx: KTOContext, data: KTOPreference) -> torch.Tensor:
  # Detached KL anchor from rolled mismatched (prompt, completion) pairs.
  comp_rolled = torch.roll(data.completion, shifts=1, dims=0)
  policy_rolled = self._policy_score(data.prompt, comp_rolled)
  ref_rolled = self._ref_score(data.prompt, comp_rolled)
  z_0 = torch.clamp(self.beta * (policy_rolled - ref_rolled).mean(), min=0.0).detach()

  r = self.beta * (output - ctx.ref_logprob)
  label_f = data.label.float()
  desirable_term = self.lambda_d * (1.0 - torch.sigmoid(r - z_0))
  undesirable_term = self.lambda_u * (1.0 - torch.sigmoid(z_0 - r))
  return (label_f * desirable_term + (1.0 - label_f) * undesirable_term).mean()
```

The example also demonstrates a **federated lambda-broadcast pattern** unique among IFED examples: per-agent label counts are stored as `nn.Parameter` scalars, accumulated in `preprocess()`, then SUM-aggregated server-side (the `aggregate()` callback branches on key name — counts use SUM, everything else MEAN), and the resulting `lambda_U = sum(n_D) / sum(n_U)` is broadcast back to every agent via `prepare()` overwriting the parameter values. Two design notes:

- The count/lambda scalars must be `nn.Parameter` (not `register_buffer`) because the C++ training loop saves only `named_parameters()` back to the server.
- They have no gradient path through `loss()`, so `Optimizer.Adam(weight_decay=0)` leaves them untouched. Using `AdamW` would decay them toward zero each step.

## Multi-dataset `preprocess()`

`preprocess()` can consume multiple datasets, just like `forward()`/`loss()`:

```python
def preprocess(self, traj: Trajectory, aux: Baseline) -> PPOContext: ...
```

See [`examples/pytorch-ppo-multi-ds/`](../../../examples/pytorch-ppo-multi-ds/README.md) for the full pattern. Records across the two datasets are matched index-wise — the agent must guarantee that `Baseline[i]` corresponds to `Trajectory[i]`.

## See also

- [Model](model.md) — `forward()`/`loss()` signature-driven binding.
- [External weights](external-weights.md) — `torch.load` baking frozen ref weights into the artifact.
- [Federate config](federate-config.md) — `preprocess_cache`, `preprocess_context_size_limit_bytes`.
- [Pitfalls](pitfalls.md) — flat layers, name shadowing.
- Examples: [`examples/pytorch-ppo/`](../../../examples/pytorch-ppo/README.md), [`examples/pytorch-ppo-multi-ds/`](../../../examples/pytorch-ppo-multi-ds/README.md), [`examples/pytorch-dpo/`](../../../examples/pytorch-dpo/README.md), [`examples/pytorch-drpo/`](../../../examples/pytorch-drpo/README.md), [`examples/pytorch-kto/`](../../../examples/pytorch-kto/README.md).
