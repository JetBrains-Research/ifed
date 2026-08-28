# Builder

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Builder

`iris.py` builds a federated plan with `ifed.build_train()`. `IrisNet` is a plain `nn.Module` —
no IFED base class — and the server phases come from a strategy object. Nothing is generated:
`build_train` assembles an ordinary `FederatedModel` and an ordinary `ifed.Plan`, the same two
objects [Script Submit](../pytorch-script/README.md) writes by hand.

## The floor

A dataset, a net and a loss:

```python
plan = ifed.build_train(net=IrisNet(), source=Iris, loss=ifed.Loss.cross_entropy)
```

`source=Iris` means "every column of `Iris`", the last numeric field becomes the target, the rest
become the features, and `FedAvg()` runs the four server phases. There is nothing else to fill in.

## The ladder

Each rung is one keyword. `iris.py` turns every one of them on; drop any and the plan still runs.

| Keyword | What it replaces |
|---|---|
| `source=` a function | `data.tensors()`, when a column has to be computed or two datasets joined |
| `target=` / `features=` | the columns picked by declaration order |
| `loss=` | `Loss.cross_entropy`, `Loss.mse`, `Loss.bce` |
| `evaluate=` | no measurement; `Evaluate(fn, holdout=, at=)` sets the split and the stages |
| `metrics=` | `Metrics()`; a subclass adds `update()`, and `register_*` picks how a score reduces |
| `strategy=` | `FedAvg()`; subclass it, or write any object with the four phases |
| `batch_size=` / `shuffle=` | 32, shuffled |
| `input_dir=` | the caller's directory; it is handed to `init(dir)` and is where the build reads its files |

None of these takes `self`. `source`, `loss` and `evaluate` are plain functions:

```python
def source(data: Iris) -> Rows: ...
def loss(output: Output, target: Target) -> torch.Tensor: ...
def evaluate(output: Output, target: Target, data: Rows) -> Scores: ...
```

`data` is optional and taken by name.

## How a score reduces

`evaluate` returns `{name: value}`. Every name it records is registered once on the
accumulator, and that registration is what says how the score is pooled — inside one agent
and then across agents:

```python
metrics = (Metrics()
           .register_avg("acc")
           .register_sum("hits")
           .register_max("petal")
           .register_histogram("classes", edges=[0.0, 1.0, 2.0, 3.0]))
```

An unregistered name raises: nothing guesses a reduction on your behalf. `register_avg` is a
row-weighted average; `register_avg(name, weighted=False)` gives every agent one vote instead
of one per row. One call takes several names.

A histogram is registered the same way, and returned as a list of bin counts where a score is
a number:

```python
return {"acc": 0.9, "classes": [12.0, 9.0, 9.0]}
```

The evaluation stage is not passed to `evaluate`: the names it records already land under
`before_train_`, `after_epoch_N_` or `after_train_`. To read the stage itself, pass a `Metrics`
subclass whose `update(output, target, ctx)` runs alongside.

## Reading the numbers back

```python
state.metrics.after_train("acc")        # KeyError names what was reported instead
state.metrics.after_epoch("acc", 1)
state.metrics.overall("loss")           # the round's own numbers: n, loss
state.metrics.histogram("classes")      # and .edges("classes")
state.metrics.names()                   # what this stage reported
```

`state.metrics.scalars` is still the raw `{key: value}` dict underneath.

## Strategies

`FedAvg` and `FedSgd` ship. Both are ordinary classes with `init`, `prepare`, `aggregate` and
`finalize`, so a change is a subclass:

```python
class Rounds(FedAvg):
  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    state = super().finalize(aggr_state, inter_state)
    print(f"round {state.round}")
    return state
```

An object of your own with those four methods works too — `Strategy` is a protocol, not a base
class. Whatever the strategy returns from `init`/`finalize` is what `task.result()` hands back.

## Running

```bash
./setup.sh                       # uv sync, and download iris.parquet
uv run python iris.py local      # this process, over iris.parquet
uv run python iris.py stgn       # a real server; needs credentials
```

`run.sh` is the same three targets for the example harness:

```bash
./run.sh test           # LocalDatastore: this process, no server, no agents
./run.sh simulation     # local `ifed server` + two `ifed agent` processes
./run.sh stgn           # a real server
```

`build_train` is newer than the last release, so until the next one this example needs the wheels
from this checkout:

```bash
make -C ../../engine/pytorch/python wheels-pure
./setup.sh && ./run.sh test
```

## See also

- [Script Submit](../pytorch-script/README.md) — the same run with the model and the four phases written out.
- [PyTorch model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `source()`/`forward()`/`loss()`.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
