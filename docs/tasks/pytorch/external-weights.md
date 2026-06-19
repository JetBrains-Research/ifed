# External weights

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / External weights

Load pretrained or frozen weights directly inside the model's `__init__`
with plain `torch.load(...)`. The values become part of the compiled
`model.pt` artifact. To also capture those weights into `ServerState`,
instantiate the model class inside the `init(dir)` callback — `init` runs
at compile time but no longer receives the model.

## When to use

- **Frozen reference models** (DPO, DRPO, KTO, distillation teachers).
  The weights never change across iterations; baking them into the
  artifact keeps them out of every iteration's network traffic.
- **Pretrained initialization** for trainable layers.
  An alternative to `ifed task run --input <path>.safetensors`, useful when
  the initial weights are part of the plan itself rather than a per-run
  input.

## Loading weights

Load inside `__init__`. Bare relative paths resolve to the plan
directory in both `ifed task play` and compilation:

```python
import torch
import torch.nn as nn
from ifed import FederatedModel, Flow, Optimizer

class MyModel(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.AdamW(lr=1e-3)))
    self.policy = nn.Linear(16, 1)
    self.reference = nn.Linear(16, 1)
    self.reference.load_state_dict(
      torch.load("ref.pt", weights_only=True)
    )
    for p in self.reference.parameters():
      p.requires_grad_(False)
```

Each `.pt` file should hold the `state_dict()` of a single submodule
(bare keys: `weight`, `bias`, ...). For models with several frozen
submodules, save one file per submodule:

```python
def __init__(self):
  super().__init__(flow=Flow.Train(optimizer=Optimizer.AdamW(lr=1e-3)))
  self.ref_fc1 = nn.Linear(16, 16)
  self.ref_fc2 = nn.Linear(16, 1)
  self.ref_fc1.load_state_dict(torch.load("ref_fc1.pt", weights_only=True))
  self.ref_fc2.load_state_dict(torch.load("ref_fc2.pt", weights_only=True))
```

Always pass `weights_only=True` so PyTorch refuses to unpickle arbitrary
Python objects.

## Freezing

`requires_grad_(False)` on a submodule has two effects:

1. The optimizer skips frozen parameters during training.
2. Frozen parameters are excluded from the federated state — agents
   only upload trainable params.

## Seeding `ServerState` in `init(dir)`

`init(dir)` runs at compile time but does not receive the model.
Instantiate the model class to read its initial weights, then filter out
frozen keys so only trainable params enter `ServerState`:

```python
def init(dir: Optional[Path]) -> ServerState:
  model = MyModel()
  policy = {k: v for k, v in model.state_dict().items()
            if not k.startswith("reference.")}
  return ServerState(model_params=policy, round=0)
```

The frozen ref weights still bake into `model.pt` exactly as before;
only how `init` reads the initial weights changed.

## File layout

```
my-task/
  plan.py
  ref.pt                # torch.save(submodule.state_dict(), ...)
  task.yaml
```

The `.pt` files are read at compile time only — they are not shipped to
agents or the server.

Generate them however you like — the `setup.sh` scripts in
[`pytorch-dpo`](../../../examples/pytorch-dpo/),
[`pytorch-drpo`](../../../examples/pytorch-drpo/), and
[`pytorch-kto`](../../../examples/pytorch-kto/) show the pattern.

## Comparison: baked weights vs. ServerState vs. `--input`

| Approach | Where weights live | Survives across iterations? | Best for |
|----------|--------------------|-----------------------------|----------|
| `torch.load(...)` in `__init__` | compiled artifact | yes (constant) | frozen ref models, fixed embeddings |
| `init()` returns ServerState | server state, shipped each iteration | yes (threaded through prepare/finalize) | trainable initial weights |
| `ifed task run --input` | iteration 0 only | no | seeding a single run |

For frozen reference models, `torch.load(...)` in `__init__` is
preferred — the artifact is uploaded once per task while ServerState
ships each iteration.

## See also

- [Model](model.md) — `FederatedModel` contract and TorchScript constraints.
- [RL recipes](rl-recipes.md) — DPO / DRPO / KTO use frozen ref models.
- Examples: [`pytorch-dpo`](../../../examples/pytorch-dpo/README.md), [`pytorch-drpo`](../../../examples/pytorch-drpo/README.md), [`pytorch-kto`](../../../examples/pytorch-kto/README.md).
