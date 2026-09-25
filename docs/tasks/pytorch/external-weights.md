# Start from existing weights

[Docs](../../README.md) / [PyTorch](README.md) / Existing weights

Load weights into an ordinary PyTorch network before passing it to a builder.

In the original [quickstart project](quickstart.md), the saved `model.pt` matches this network:

```python
from pathlib import Path
import torch
from torch import nn
import ifed
from plan import Iris

net = nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3))
weights = Path(__file__).with_name("model.pt")
net.load_state_dict(torch.load(weights, weights_only=True))
plan = ifed.build_train(
    net=net, source=Iris, target="species", loss=ifed.Loss.cross_entropy,
)
```

Submit `plan` with your datastore to continue training from those weights. Use `build_evaluate` to [measure them without training](evaluate.md).

## Freeze layers

Before building, disable gradients on the layers you want to keep fixed:

```python
net[0].requires_grad_(False)
```

Frozen parameters stay in the network supplied to agents, but are excluded from training updates and the returned parameter dictionary. To restore a partial result, construct the same network with its original frozen weights and load the returned trainable weights with `strict=False`. Check that any missing keys are exactly the frozen parameters you expect.

[The custom-state example](../../../examples/pytorch-custom-state/README.md) demonstrates trainable policies and frozen references together.

## Locate assets explicitly

Use `Path(__file__).with_name(...)` in scripts, or an explicit asset directory in notebooks. Files loaded while constructing the network are read immediately, relative to the current working directory. Passing `input_dir=` later cannot change an earlier `torch.load` call.

Keep asset loading separate from remote callbacks. Loading weights before the build puts their values into the task; it does not make arbitrary local files available on the server.
