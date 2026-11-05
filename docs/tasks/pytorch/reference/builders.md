# Plan builders

[PyTorch](../README.md) / [Reference](../sdk-reference.md) / Builders

All builders return a `Plan` for `submit` or `session`. Import them from `ifed`.

## `build_train`

```python
build_train(*, net, loss, source=None, generator=None, target="target", batch_size=32,
            shuffle=True, evaluate=None, metrics=None, strategy=None,
            input_dir=None) -> Plan
```

| Argument | Contract |
|---|---|
| `net` | Ordinary `nn.Module`, or an already traced/scripted network. Its initial weights seed training. |
| `source` | Dataset class, annotated source function, or `Source` instance. Pass exactly one of `source` and `generator`. See input binding below. |
| `generator` | Zero-argument function `generator() -> Rows`, or a `Source` instance with `forward(self) -> Rows`. Creates all rows once per agent per round without reading datasets. |
| `loss` | Function `(output, target) -> Tensor`, optionally also accepting `data: Rows`. Return a scalar batch mean. |
| `target` | Source tensor used as labels; excluded from network inputs. |
| `batch_size` | Rows per batch; `None` uses all training rows. |
| `shuffle` | Shuffle training rows each local epoch. |
| `evaluate` | `Evaluate(fn, holdout=0.2, at=EvalStage.AFTER_TRAIN)` or a bare function with those defaults. |
| `metrics` | `Metrics` or a subclass. Register every name returned by `evaluate`. Training adds overall `n` and `loss`. |
| `strategy` | Defaults to `FedAvg()`; owns aggregation and local optimizer/epoch settings. |
| `input_dir` | Existing directory used during compilation; defaults to the caller's directory. It cannot change paths already read while constructing `net` or `source`. |

See [training](../model.md), [options](../federate-config.md) and [metrics](../metrics.md).

For generated or simulated training data, pass `generator=`:

```python
def synthetic() -> ifed.Rows:
    x = torch.randn(100, 1)
    return {"x": x, "target": 2 * x.squeeze(1)}

plan = ifed.build_train(net=MyNet(), generator=synthetic, loss=ifed.Loss.mse)
```

The network's argument names still select the generated tensors. A generator returns a
dictionary of batched tensors, not a Python iterator. It requires no datasets; use
`LocalDatastore()` for a local run and `plan.loss(params, [])` to score its generated rows.
Local generator runs use one agent. For federated runs with multiple agents, set
`FederatedDatastore(cardinality=...)`.
`submit` and `session` reject nonempty datastore dataset lists for generator plans.
The generator signature must be strictly empty, including optional parameters and
`**kwargs`. To configure a generator, store settings on a `Source` instance and implement
`forward(self) -> Rows`.

## `build_evaluate`

```python
build_evaluate(*, net, source, evaluate, target="target", batch_size=1024,
               metrics=None, strategy=None, input_dir=None) -> Plan
```

Same input-binding contract as training. `evaluate` is a required plain function; no `Evaluate` wrapper, holdout or training loss is used. Every source row is evaluated against the weights in `net`. The default `MetricAgg()` pools metrics and returns `params=None`; `FedAvg`/`FedSgd` require parameters and are unsuitable here.

Metrics have no stage prefix. A plain `Metrics` accumulator reports only registered scores; built-in accumulators also report counts. Repeated iterations replace the previous metrics rather than pooling across iterations. [Guide](../evaluate.md).

## `build_collect`

```python
build_collect(*, map, reduce, input_dir=None) -> Plan
```

`map(dataset: MyDataset, ...) -> AgentStats` is a function or `Mapper` instance. Dataset arguments must be annotated; the return must be a typed `NamedTuple`. The map executes on each agent.

`reduce(states: List[AgentStats]) -> ResultState` is a function or `Reducer` instance's `reduce` method. It receives the entire list in Python and produces the result of `task.result()`. Validate contributions here: training strategies' checks do not apply. Each iteration replaces the previous result. [Guide](../collect.md).

### The empty state each class starts from

Collection derives an initial state from the result type's annotations. Use `Reducer.init() -> ResultState` to supply an explicit initial value. Do not assume an initial state is a completed reduction.

## Input binding

`Rows` is `Dict[str, torch.Tensor]`; all tensors returned by a training/evaluation source must have a row dimension with the same positive row count. An empty dictionary or zero rows fails that agent attempt with `SOURCE_EMPTY`; a scalar tensor fails with `SOURCE_RANK_INVALID`. `Output`, `Target` and `LossValue` are tensor aliases. `Scores` is a dictionary of names to scalar floats or lists of histogram counts.

- A Dataset class selects every numeric field except `target`, flattens each field per row and concatenates in declaration order into one float matrix. Strings are rejected. The network must take one tensor argument.
- A custom source function is `source(data: MyDataset, ...) -> Rows`. Each network forward argument reads the tensor with the same name. No automatic reshaping or casting occurs; extra tensors are available through `data` in loss/evaluation.
- `Source` subclasses implement that signature as `forward(self, ...)`. Source state accompanies the task but is not trained or aggregated. Trainable parameters are rejected. Pass an unscripted `Source`; only `net` accepts a precompiled module.
- Source preprocessing runs on CPU, including registered buffers and frozen layers; see [device constraints](../gpu.md#preprocessing-stays-on-cpu).
- A traced network's tuple output is read through its first element. Ensure the trace represents the inputs and control flow you intend to run, and test its [device compatibility](../gpu.md#traced-network-portability). Moving weights does not rewrite device constants captured by tracing.

## `Evaluate`

`Evaluate(fn, *, holdout=0.2, at=EvalStage.AFTER_TRAIN)` reserves a random fraction in `(0, 1)` for evaluation during training. Combine `EvalStage` flags with `|`. The function is `(output, target) -> Scores`, optionally with `data: Rows`. A metrics subclass's `update(output, target, ctx)` runs alongside it. Each agent needs nonempty training and holdout partitions after preprocessing. A one-row source, or a fraction too small to reserve a row, fails that attempt with `INSUFFICIENT_ROWS_FOR_HOLDOUT`.

## `Source`, `Mapper`, `Reducer`

Use these bases to carry configuration alongside the corresponding function. `Source` and `Mapper` are module bases whose `forward` methods are compiled; `Reducer.reduce` runs as Python. Sources and mappers cannot own trainable parameters. Ordinary Python resources should be loaded during construction, not inside compiled methods.

## `Loss`

`Loss.cross_entropy`, `Loss.bce` and `Loss.mse` are ready-made loss functions. Binary and regression helpers squeeze the final singleton output dimension. See [loss shapes](../model.md#choose-the-loss).
