# Train your own model

[IFED](../../../README.md) / [Docs](../../README.md) / [PyTorch](README.md) / Training

Start with an ordinary PyTorch network and pass it to `build_train`. This guide extends the [quickstart's `plan.py`](quickstart.md).

## Choose the network

Add this class above `build()` in `plan.py`:

```python
class IrisNet(nn.Module):
    def __init__(self):
        super().__init__()
        self.hidden = nn.Linear(4, 16)
        self.output = nn.Linear(16, 3)

    def forward(self, features: torch.Tensor) -> torch.Tensor:
        return self.output(torch.relu(self.hidden(features)))
```

Replace `build()` with:

```python
def build() -> ifed.Plan:
    return ifed.build_train(
        net=IrisNet(),
        source=Iris,
        target="species",
        loss=ifed.Loss.cross_entropy,
        strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Adam(lr=0.001)),
        batch_size=32,
    )
```

Run `uv run python plan.py` as before. The script still prints metrics and saves weights. Load those weights into `IrisNet` when using this version of the example.

With `source=Iris`, IFED flattens each numeric non-target field and concatenates them in declaration order. The network receives a float tensor of shape `[batch_size, 4]`; it returns three class scores per row. For cross-entropy, return logits and use integer labels from 0 to 2.

## Prepare different inputs

Use a [source function](virtual-datasets.md) when you need to select features, filter rows, encode text or combine datasets. It returns named tensors. Each argument of the network's `forward()` reads the tensor with the same name; `target=` selects the labels separately.

For example, the `IrisNet` above needs a `"features"` tensor from a custom source. An `nn.Sequential` network needs `"input"`, the name of its forward argument. Custom sources control shapes and dtypes; IFED does not reshape their outputs for you.

## Choose the loss

The built-in losses cover common tasks:

| Loss | Network output and target |
|---|---|
| `ifed.Loss.cross_entropy` | Class logits `[N, classes]`; integer labels `[N]` |
| `ifed.Loss.bce` | Binary logits `[N, 1]`; targets `[N]` between 0 and 1 |
| `ifed.Loss.mse` | Predictions `[N, 1]`; numeric targets `[N]` |

The binary and regression helpers squeeze the output's last singleton dimension. For other output shapes, provide a custom loss.

For a custom loss, define a function in `plan.py` and pass it as `loss=loss`:

```python
def loss(output: ifed.Output, target: ifed.Target) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(
        output, target.long(), label_smoothing=0.1,
    )
```

Return one scalar mean loss for the batch. A third parameter, `data: ifed.Rows`, gives the loss access to other tensors returned by your source.

## Model compatibility

Networks, source functions and loss functions must support TorchScript compilation. Use typed tensor operations and supported PyTorch layers; a custom `nn.Module` such as `IrisNet` is supported. Keep data loading and ordinary Python file operations outside these functions.

For models that cannot be scripted, see the [traced-model example](../../../examples/pytorch-text-session/README.md). Test locally before submitting to agents. [Pretrained weights](external-weights.md) and [device selection](gpu.md) have their own guides.

## Next

[Supply your data](datasets.md), [adjust training options](federate-config.md), or [add evaluation](metrics.md). Full arguments: [`build_train`](reference/builders.md#build_train). Custom agent lifecycles: [`FederatedModel`](reference/custom-models.md#federatedmodel).
