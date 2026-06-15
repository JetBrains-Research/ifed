# Evaluation

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / Evaluation

Hold out a fraction of each agent's data and compute metrics (accuracy, loss, etc.) on it during training. The framework runs `evaluate()` under `torch.no_grad()` in `model.eval()` mode — no manual toggling needed.

## How to use

**1. Add `evaluate()` to your model.** It receives the forward output, the batch dict from `source()`, the `EvalStage` flag, and the epoch. Feed a [metrics accumulator](../tasks/pytorch/metrics.md):

```python
from ifed import EvalStage, EvalContext, MulticlassMetrics

class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(...)
    self.metrics = MulticlassMetrics(num_classes=3)

  def evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor],
               stage: EvalStage, epoch: int = -1) -> None:
    self.metrics.update(output, data["label"].long(), EvalContext(stage, epoch))

  def dump(self) -> AgentState:
    return AgentState(params=dump_params(self), metrics=self.metrics.collect())
```

The accumulator is agent-local (not part of the federated state) and resets every round (each round runs in a fresh process). `collect()` packs the metrics into the dict you ship back in `dump()`.

**2. Enable evaluation in the model constructor:**

```python
from ifed import Flow, Optimizer, TrainEvaluate, EvalStage

def __init__(self):
  super().__init__(
    flow=Flow.Train(
      optimizer=Optimizer.Sgd(lr=0.01),
      evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2),
    ),
    batch_size=32,
  )
```

`dataset_frac` is the fraction of records held out for the test split. The first `N × (1 − frac)` records (from `source()`) go to training; the rest to evaluation.

## Stages

`EvalStage` is an `IntFlag` — combine with `|`:

| Stage | Value | When | Typical use |
|---|---|---|---|
| `BEFORE_TRAIN` | 1 | Before any SGD | Baseline metrics on incoming weights |
| `AFTER_EPOCH` | 2 | After each epoch | Track convergence during training |
| `AFTER_TRAIN` | 4 | After all epochs | Final metrics for this round |

Example: `stage=EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN` evaluates both before and after training, so you can measure improvement per round. `EvalContext` namespaces metric keys by stage so they don't collide.

## Reference

- [Model — evaluation](../tasks/pytorch/model.md#evaluation) — full method contract.
- [Metrics](../tasks/pytorch/metrics.md) — accumulators and server-side aggregation.
- [Federate config](../tasks/pytorch/federate-config.md) — `TrainEvaluate` fields.

## See also

- [Multi-epoch](multi-epoch.md) — `AFTER_EPOCH` is useful when `local_epochs > 1`.
- [Optimizers](optimizers.md) — pair evaluation with the right optimizer.
