# Evaluate during training

[IFED](../../../README.md) / [Docs](../../README.md) / [PyTorch](README.md) / Metrics

Hold out some of each agent's rows and measure the model after training. These changes extend the original [quickstart `plan.py`](quickstart.md).

## Add accuracy

Define this function above `build()`:

```python
def accuracy(output: ifed.Output, target: ifed.Target) -> ifed.Scores:
    correct = (output.argmax(dim=1) == target.long()).float()
    return {"acc": float(correct.mean().item())}
```

Replace `build()` with:

```python
def build() -> ifed.Plan:
    return ifed.build_train(
        net=nn.Sequential(nn.Linear(4, 16), nn.ReLU(), nn.Linear(16, 3)),
        source=Iris,
        target="species",
        loss=ifed.Loss.cross_entropy,
        evaluate=ifed.Evaluate(accuracy, holdout=0.2),
        metrics=ifed.Metrics().register(avg=["acc"]),
        strategy=ifed.FedAvg(optimizer=ifed.Optimizer.Sgd(lr=0.01)),
    )
```

`holdout=0.2` reserves 20% of each agent's source rows for evaluation. The split is sampled randomly each iteration using a separate generator seeded at runtime after the source returns. Calling `torch.manual_seed` in the plan cannot select the holdout. Evaluation runs after training by default, without gradients, on the held-out rows.

`register(avg=["acc"])` declares how to combine batch and agent scores. The default average is weighted by row count, so an agent with more evaluated rows contributes proportionally more.

To view metrics while a remote task runs, choose a [training metrics backend](../metrics-backends.md) and publish values from a server callback. You can also write the returned metrics to TensorBoard files locally. Both paths are separate from this accumulator.

## Read the result

After `state = task.result()` in `main()`, add:

```python
print("training loss:", state.metrics.overall("loss"))
print("input records:", state.metrics.overall("n"))
print("held-out accuracy:", state.metrics.after_train("acc"))
```

With `FedAvg`, `n` counts rows in the first input dataset before preprocessing and holdout, once per iteration even with several local epochs. With `FedSgd`, it counts rows actually trained on. These metrics describe the final iteration, not the entire training history. The quickstart uses random data; use real labeled data before interpreting accuracy as model quality.

## Choose when to evaluate

Replace the `evaluate=` argument to compare before and after local training:

```python
evaluate=ifed.Evaluate(
    accuracy,
    holdout=0.2,
    at=ifed.EvalStage.BEFORE_TRAIN | ifed.EvalStage.AFTER_TRAIN,
),
```

Read the two scores with `state.metrics.before_train("acc")` and `state.metrics.after_train("acc")`. `AFTER_EPOCH` measures after each local epoch; use `state.metrics.after_epoch("acc", epoch=0)` for the first.

## Add other metrics

Register custom scalar names under `avg`, `sum`, `min` or `max`. The evaluation function returns those names with one value per batch. For histograms, register bin boundaries under `histogram` and return a list of counts, one per bin. Use the same boundaries for every contribution.

For standard classification or regression statistics, use a built-in accumulator alongside the evaluation function:

| Accumulator | Statistics | Derive scores with |
|---|---|---|
| `MulticlassMetrics(3)` | Correct predictions and per-class counts | `multiclass_metrics(bundle, 3)` |
| `BinaryMetrics()` | Binary confusion counts; optional AUC histograms | `classification_metrics(bundle)` |
| `RegressionMetrics()` | Error sums and target moments | `regression_metrics(bundle)` |

For example, change the builder's `metrics=` to `ifed.MulticlassMetrics(3).register(avg=["acc"])`. After receiving the result:

```python
derived = ifed.multiclass_metrics(state.metrics, 3)
print("macro F1:", derived.after_train("macro_f1"))
```

The helper computes scores from pooled counts. The [evaluation example](../../../examples/pytorch-evaluate/README.md) also demonstrates binary AUC and threshold selection.

## Reserved names

Return every registered metric on every evaluation call, even when its value is zero. Do not put data-dependent conditions around metric names. Invalid scalar or histogram contributions are skipped as a whole by the built-in aggregation strategies, including their model parameters. This includes non-numeric row counts, scores, averaging weights, histogram counts and boundaries; too many skips fail the iteration.

The builder supplies training `n` and `loss`. Accumulators also own their built-in names. Choose distinct custom names, and let IFED supply stage prefixes such as `after_train_`. See [metrics reference](reference/metrics.md) for the full naming and reduction contracts.

Next: [evaluate an existing model](evaluate.md) without training it.
