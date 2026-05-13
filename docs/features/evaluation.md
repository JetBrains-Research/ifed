# Evaluation

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Evaluation

Hold out a fraction of each agent's data and compute metrics (accuracy, loss, etc.) on it during training. The framework runs `evaluate()` under `torch.no_grad()` in `model.eval()` mode — no manual toggling needed.

## How to use

**1. Add `evaluate()` to your model.** It receives the forward output, the same dataset bindings as `forward()`, and an `EvalStage` flag:

```python
from ifed import EvalStage

class IrisClassifier(nn.Module):
  def __init__(self):
    super().__init__()
    ...
    self.register_buffer("acc_sum", torch.zeros(1))
    self.register_buffer("n", torch.zeros(1))

  def evaluate(self, output: torch.Tensor, data: Iris, stage: EvalStage) -> None:
    pred = output.argmax(dim=-1)
    self.acc_sum += (pred == data.species.long()).sum().float()
    self.n += float(data.species.numel())
```

Use `register_buffer` for accumulators — they are agent-local (not part of the federated state). Zero them in `load()`, read them in `dump()`.

**2. Enable evaluation in `federate()`:**

```python
@staticmethod
def federate() -> FederateConfig:
  return FederateConfig(
    flow=Flow.Train(
      optimizer=Optimizer.Sgd(lr=0.01),
      evaluate=Flow.Train.Evaluate(
        stage=EvalStage.AFTER_TRAIN,
        dataset_frac=0.2,
      ),
    ),
  )
```

`dataset_frac` is the fraction of records held out for the test split. The first `N × (1 − frac)` records go to training; the rest to evaluation.

## Stages

`EvalStage` is an `IntFlag` — combine with `|`:

| Stage | Value | When | Typical use |
|---|---|---|---|
| `BEFORE_TRAIN` | 1 | Before any SGD | Baseline metrics on incoming weights |
| `AFTER_EPOCH` | 2 | After each epoch | Track convergence during training |
| `AFTER_TRAIN` | 4 | After all epochs | Final metrics for this round |

Example: `stage=EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN` evaluates both before and after training, so you can measure improvement per round.

## Example

[pytorch-iris-classification](../../examples/pytorch-iris-classification/README.md) — `evaluate()` computing accuracy on a 20% test split.

## Reference

- [Model — evaluation](../tasks/pytorch/model.md#evaluation) — full method contract, signature rules, buffer lifecycle.
- [Federate config](../tasks/pytorch/federate-config.md) — `Flow.Train.Evaluate` fields.

## See also

- [Multi-epoch](multi-epoch.md) — `AFTER_EPOCH` is useful when `local_epochs > 1`.
- [Optimizers](optimizers.md) — pair evaluation with the right optimizer.
