# Scoring a net with `build_evaluate`

[IFED](../../README.md) / [Docs](../../docs/README.md) / [Examples](../../docs/examples/README.md) / pytorch-evaluate

Measure a model against data you cannot see. Every agent scores the same weights on its own
rows and reports the numbers; the server pools them. No gradient, no weights on the wire.

```python
plan = ifed.build_evaluate(net=net, source=Iris, target="species", evaluate=accuracy,
                           metrics=ifed.Metrics().register(avg=["acc"]))
```

The weights measured are the ones `net=` carries into `model.pt`. That is the whole contract:
`prepare` sends no parameters and `finalize` carries none back, so every agent scores exactly
those weights — and loading a checkpoint into the net before the build is how you choose which.

This script does both halves in order: `build_train` for five rounds, then `build_evaluate`
over the weights that produced.

## Running

```bash
./setup.sh                  # downloads iris.parquet
uv run python iris.py local # train and then score this machine's parquet as two agents
```

Output:

```
trained:  loss=0.239 -- a training round reports its own
measured: acc=0.960 over n=300 rows -- every row held, under the plain name accuracy() returned
  accuracy: 0.960
  macro_precision: 0.964
  macro_recall: 0.960
  macro_f1: 0.960
loss reported: False, parameters returned: None
```

Two agents each hold the same 150-row file, so `n` is 300. The net starts from a fresh random
init every run, so both numbers move between runs -- five rounds is not enough to settle them.

Against a cluster: `uv run python iris.py stgn`, or `./run.sh stgn`.

## Not the same as `build_train(evaluate=...)`

`accuracy()` fits both, and the two measure different things:

| | `build_train(evaluate=Evaluate(fn, holdout=0.2))` | `build_evaluate(evaluate=fn)` |
|---|---|---|
| rows scored | the 20% holdout, redrawn every round | every row `source()` returns |
| when | scheduled around the local epochs | the round *is* the measurement |
| name | `after_train_acc` — the stage is in the name | `acc` — nothing schedules it |
| weights | whatever that round arrived at | the ones baked into `model.pt` |

So `holdout=` and `at=` are refused here: both schedule a measurement inside training, and this
flow has no training to schedule around. Pass the bare function.

`train()` in this script passes no `evaluate=` at all, which is why it reports only its loss:
one measurement is the point, and the round below is it.

## What the round reports

`evaluate` is the only thing this flow produces, and every name it returns must be registered
on `metrics` first — that registration says how the score reduces across agents:

```python
metrics=ifed.Metrics().register(avg=["acc"])
```

A typed accumulator adds its own numbers on top. `MulticlassMetrics(3)` is what gives this
example `n` and the per-class tallies; `multiclass_metrics(bundle, 3)` then derives the rates:

```python
metrics=ifed.MulticlassMetrics(CLASSES).register(avg=["acc"])
...
derived = ifed.multiclass_metrics(state.metrics, CLASSES)   # accuracy, macro_f1, per-class
```

With a plain `Metrics()` the round reports the score and nothing else — no `n`, and no `loss`
in either case, because nothing took a gradient to report one.

Return the same names on every agent, unconditionally. The round keeps the largest group whose
names match exactly and skips the rest, so a name emitted only when the data asks for it —
`if hot > 0: scores["rare"] = ...` — drops whichever agents did not hit that branch.

## Defaults worth knowing

| | |
|---|---|
| `strategy=` | `MetricAgg()` — pools metrics, carries no parameters. `FedAvg`/`FedSgd` here find every agent unusable and the round fails on the server in round one: they average parameters and this flow sends none |
| iterations | `ifed.submit` runs **one**; nothing carries forward, so a second round would re-measure the same weights and replace the first pool |
| `batch_size=` | `1024`, against `build_train`'s 32 — no optimizer steps, so the batch only sets how many passes the round makes. Lower it for a wide net: 1024 rows still hold ~32x the activations of 32 |
| `loss=` | there is none to pass: no gradient, so no `loss` scalar and no `plan.loss` either |

## Where this fits

[pytorch-collect](../pytorch-collect/README.md) measures the data, this measures the model, and
[pytorch-builder](../pytorch-builder/README.md) trains one. All three are the same `ifed.Plan`
to everything downstream.
