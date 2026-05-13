# Reinforcement learning

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Reinforcement learning

RL plans need a per-record auxiliary tensor — advantages, reference log-probs — that depends on model state but is consumed by `loss()` on every batch. IFED provides this via a `preprocess(...) -> Ctx` method whose return type IS the context class. For DPO/DRPO/KTO, freezing reference layers with `requires_grad_(False)` is auto-detected: the agent excludes those params from its upload, and `preprocess_cache=True` caches the reference output across iterations.

## How to use

Add a `preprocess(self, data: ...) -> SomeContext` method whose return annotation is a plain `@dataclass` with `torch.Tensor` fields, and accept that context as a parameter on `loss()`:

```python
from dataclasses import dataclass

@dataclass
class DPOContext:
  ref_chosen_logprob: torch.Tensor
  ref_rejected_logprob: torch.Tensor

class DPOModel(nn.Module):
  def __init__(self):
    super().__init__()
    # ... policy_* and ref_* layers; ref_* layers call requires_grad_(False)
    # so compile_plan auto-emits exclude_param_prefixes. See examples/pytorch-dpo.

  def preprocess(self, data: Preference) -> DPOContext:
    return DPOContext(
      ref_chosen_logprob=self._ref_score(data.prompt, data.chosen),
      ref_rejected_logprob=self._ref_score(data.prompt, data.rejected),
    )

  def loss(self, output, ctx: DPOContext, data: Preference) -> torch.Tensor: ...

  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      flow=Flow.Train(optimizer=Optimizer.AdamW(lr=1e-3), local_epochs=2),
      preprocess_cache=True,   # ref weights frozen → safe to cache across iterations
    )
```

`preprocess()` runs once per round under `torch.no_grad()` over the full local dataset; the returned tensors are sliced batch-by-batch and passed to `loss()`. `preprocess_cache` defaults to `False` (recompute every iteration); set it to `True` only when the cached values depend on **frozen** weights.

## Example

[pytorch-dpo](../../examples/pytorch-dpo/README.md) — DPO with frozen reference and `preprocess_cache=True`.
[pytorch-ppo](../../examples/pytorch-ppo/README.md) — PPO with `preprocess_cache=False` (value baseline depends on current weights).
[pytorch-drpo](../../examples/pytorch-drpo/README.md) — DRPO with KL penalty.
[pytorch-kto](../../examples/pytorch-kto/README.md) — KTO with unpaired preferences, asymmetric prospect-theoretic loss, batch-rolled `z_0` KL anchor, and federated lambda broadcast through the state-dict.
[pytorch-ppo-multi-ds](../../examples/pytorch-ppo-multi-ds/README.md) — multi-dataset preprocess.

## Reference

- [RL recipes](../tasks/pytorch/rl-recipes.md) — full `preprocess()` / context-dataclass / frozen-reference reference.
- [Federate config](../tasks/pytorch/federate-config.md) — `preprocess_cache`, `preprocess_context_size_limit_bytes`.
- [External weights](../tasks/pytorch/external-weights.md) — baking frozen reference weights into `model.pt` via `__init__`.

## See also

- [Multi-dataset](multi-dataset.md) — `preprocess()` accepts the same signature-driven binding.
- [Aggregation](aggregation.md) — RL plans bake frozen reference weights into `model.pt` via `__init__`; the user's `init(model)` extracts the policy keys and ServerState carries only those.
- [Virtual datasets](virtual-datasets.md) — RL replay buffers are a common generator use case.
