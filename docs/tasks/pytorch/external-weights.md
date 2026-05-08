# External weights

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / External weights

Load external weights — pretrained policies, frozen reference models,
embedding tables — directly inside `nn.Module.__init__` with plain
`torch.load(...)`. The values become part of the scripted `model.pt`
artifact at compile time. The server's `init(model)` callback receives
the same compiled model so it can seed `ServerState` from the same
weights without re-loading them.

## When to use

- **Frozen reference models** (DPO, DRPO, KTO, distillation teachers).
  The weights never change across iterations; baking them into the
  artifact keeps them out of every iteration's network traffic.
- **Pretrained initialization** for trainable layers.
  An alternative to the runtime `ifed task run --in <path>.safetensors`
  flag, useful when the initial weights are part of the plan itself
  rather than a per-run input.

## How it works

`__init__` is the single contract for model setup — both architecture and
loaded weights. `compile_plan.py` instantiates your `nn.Module`, then
runs `torch.jit.script(model)` on the instance. Any tensor values present
in the model's parameters at scripting time are serialized into
`model.pt`. So the recipe is: load the values inside `__init__`, then
let scripting capture them.

```python
import torch
import torch.nn as nn
from pathlib import Path

class MyModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.policy = nn.Linear(16, 1)
    self.reference = nn.Linear(16, 1)
    self.reference.load_state_dict(
      torch.load("ref.pt", weights_only=True)
    )
    for p in self.reference.parameters():
      p.requires_grad_(False)
```

`compile_plan.py` `chdir`s to the plan dir at start, so bare relative
paths (`torch.load("ref.pt", ...)`, `open("ref.pt")`) work in `__init__`.
The same applies in `python plan.py` direct-run mode (`ifed task test`
sets cwd to the plan dir). `Path(__file__).parent` also resolves to the
plan dir because the AST-rewritten wrapper class is written next to
your `plan.py` during compile (with a `_ifed_wrapper_*.py` prefix) and
removed afterward.

On the server, `init(model)` receives the compiled `model.pt` (a
`torch.jit.ScriptModule`) so you can inspect its `state_dict()` to seed
`ServerState`. The same artifact is the single source of truth for both
agent and server: agents load `model.pt` for training; the server loads
the same `model.pt` once at task start.

```python
def init(model: MyModel) -> ServerState:
  policy = {k: v for k, v in model.state_dict().items()
            if not k.startswith("reference.")}
  return ServerState(model_params=policy, round=0)
```

`runner.py` always calls `plan.init(model)` with the loaded
ScriptModule. Plans must declare `def init(model)` — `init()` with no
argument is no longer supported.

Each pretrained file should hold the state_dict of a single submodule
(bare keys: `weight`, `bias`, ...). For models with several frozen
submodules, save one file per submodule and load each explicitly:

```python
def __init__(self):
  super().__init__()
  self.ref_fc1 = nn.Linear(16, 16)
  self.ref_fc2 = nn.Linear(16, 1)
  self.ref_fc1.load_state_dict(torch.load("ref_fc1.pt", weights_only=True))
  self.ref_fc2.load_state_dict(torch.load("ref_fc2.pt", weights_only=True))
```

`requires_grad_(False)` on the reference submodule has two effects:

1. The optimizer in the agent's training loop only includes `requires_grad=True`
   params, so the frozen weights never receive a gradient step.
2. `compile_plan.py` auto-detects frozen prefixes (`reference.` here) and
   emits `exclude_param_prefixes` in the federate config. The agent strips
   those keys from its output state, so frozen weights never enter the
   aggregate or any subsequent ServerState.

## File layout

```
my-task/
  plan.py
  ref.pt                # state_dict produced by torch.save(submodule.state_dict(), ...)
  task.yaml
```

For multiple frozen submodules, use one .pt file per submodule:

```
my-task/
  plan.py
  ref_fc1.pt
  ref_fc2.pt
  task.yaml
```

The `.pt` files stay on the user's machine — they are read at compile
time and baked into `model.pt`. They are not bundled into the server
plan or shipped to agents.

Generate the .pt files however you like — `make_ref_model.py` scripts in
the [`pytorch-dpo`](../../../examples/pytorch-dpo/), [`pytorch-drpo`](../../../examples/pytorch-drpo/),
and [`pytorch-kto`](../../../examples/pytorch-kto/) examples show the pattern.

## Single artifact, two consumers

`model.pt` is the single source of truth for both consumers in a
federated task:

- **Agents** load `model.pt` and run forward / loss / preprocess against
  it.
- **Server** also loads `model.pt` at task start and passes it to
  `init(model)`. The same baked-in tensors that drive agent training
  also seed the server's initial state.

The frozen ref weights live there once. `ServerState` only carries the
trainable subset (filtered by frozen prefix in `init(model)`).

## Comparison: artifact-baked vs. ServerState vs. `--in`

| Approach | Where weights live | Survives across iterations? | Best for |
|----------|--------------------|-----------------------------|----------|
| `torch.load(...)` in `__init__` | scripted `model.pt` artifact | yes (artifact is constant) | frozen ref models, fixed embeddings |
| `plan.init()` returns ServerState | server state, shipped each iteration | yes (threaded through prepare/finalize) | trainable initial weights |
| `ifed task run --in path.safetensors` | task's source state, iteration 0 only | no — `finalize()` produces iteration 1's state from `aggregate()` | seeding a single run with task-specific pretrained weights |

For a frozen reference model, `torch.load(...)` in `__init__` is preferred
because the artifact is uploaded once per task while ServerState ships
each iteration.

## Edge cases

- **`ifed task test .` mode**: `plan.py` runs as `__main__` with cwd set
  to the plan dir, so bare relative paths in `__init__` resolve the same
  as during compile. The eager `test()` constructs the model directly
  (`model = MyModel()`); `__init__` loads the ref weights the same way.
- **Strict mode**: `submodule.load_state_dict(...)` defaults to
  `strict=True` and fails loudly on any key mismatch — exactly the right
  strictness for per-submodule pretrained files. If you intentionally
  want partial loads, pass `strict=False` explicitly.
- **`weights_only=True`**: pass it to `torch.load` so PyTorch refuses to
  unpickle arbitrary Python objects. Safe default for state_dict files.

## See also

- [Model](model.md) — the `nn.Module` and TorchScript constraints.
- [RL recipes](rl-recipes.md) — DPO / DRPO / KTO use frozen ref models.
- Examples: [`examples/pytorch-dpo/`](../../../examples/pytorch-dpo/README.md), [`examples/pytorch-drpo/`](../../../examples/pytorch-drpo/README.md), [`examples/pytorch-kto/`](../../../examples/pytorch-kto/README.md).
