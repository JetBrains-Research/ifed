# Builder

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Builder

`iris.py` builds a federated plan with `ifed.build_train()`. `IrisNet` is a plain `nn.Module` —
no IFED base class — and the server phases come from a strategy object. `build_train` assembles
an ordinary `FederatedModel` and an ordinary `ifed.Plan`, the same two objects [Script Submit](../pytorch-script/README.md) writes by hand.

## The floor

A Source prepares the tensors the net reads:

```python
plan = ifed.build_train(
  net=IrisNet(), source=source, target="species", loss=ifed.Loss.cross_entropy,
)
```

The `source()` in `iris.py` constructs `x`, a five-column matrix, and retains `species` for
loss and the other tensors used by evaluation. `IrisNet.forward(x)` receives that matrix
unchanged. `FedAvg()` supplies the four server phases.

## The ladder

The builder accepts the following configuration:

| Keyword | What it replaces |
|---|---|
| `source=` a function or an `ifed.Source` | `data.tensors()`, when a column has to be computed, two datasets joined, or the transform holds data of its own |
| `target=` | the Source output used as the label; defaults to `"target"` for every source |
| `loss=` | `Loss.cross_entropy`, `Loss.mse`, `Loss.bce` |
| `evaluate=` | no measurement; `Evaluate(fn, holdout=, at=)` sets the split and the stages |
| `metrics=` | `Metrics()`; a subclass adds `update()`, and `register()` picks how a score reduces |
| `strategy=` | `FedAvg()`; subclass it, or write any object with the four phases |
| `batch_size=` / `shuffle=` | 32, shuffled |
| `input_dir=` | the caller's directory; it is where the build stands, so `init()` and the model's `__init__` read their files relative to it |

None of these takes `self`. `source`, `loss` and `evaluate` are plain functions:

```python
def source(data: Iris) -> Rows: ...
def loss(output: Output, target: Target) -> torch.Tensor: ...
def evaluate(output: Output, target: Target, data: Rows) -> Scores: ...
```

`data` is optional and taken by name.

## What the net is handed

For a Source function or `ifed.Source` instance, each `forward` argument reads the tensor
of the same name. A Dataset class uses the tabular shortcut described below.

```python
def forward(self, x: torch.Tensor) -> torch.Tensor: ...
# receives source_output["x"]

def forward(self, input_ids: torch.Tensor) -> torch.Tensor: ...
# receives source_output["input_ids"], preserving integer dtype
```

Source owns preparation: stacking, reshaping, casting, tokenization, and feature selection.
For a tabular matrix, construct it in Source and return it under the network's argument name:

```python
def source(data: Iris) -> Rows:
  return {
    "x": torch.stack([data.petal_length.tensor(), data.petal_width.tensor()], dim=1),
    "species": data.species.tensor(),
  }
```

A stock `nn.Linear` names its argument `input`, so its Source must return `"input"`.
`source=Iris` constructs one float matrix from every numeric field except the target. Fields
follow declaration order; vector and matrix fields flatten per row in row-major order. This
shortcut requires exactly one network argument, whose name does not matter. String fields
produce an error asking for a Source function to encode or exclude them.

For tabular data, the Dataset shortcut is enough:

```python
class Samples(ifed.Dataset):
  input = ifed.Float(4)
  target = ifed.Float()

plan = ifed.build_train(net=torch.nn.Linear(4, 1), source=Samples, loss=ifed.Loss.mse)
```

Loss reads `target` by default for every Source form. Set `target=` to use another name;
the builder never chooses a label by field order.

A custom Source must supply every declared network argument, including optional ones. Extra outputs
remain available to loss and evaluation but are not passed to the network.
Argument names come from the Python signature or TorchScript schema, including traced models.
For `forward(input_ids, mask)`, returning `{"mask": mask, "target": labels, "input_ids": ids}`
calls `net(ids, mask)`; dictionary order does not affect binding.

**Migration:** `features=` is removed. Custom Sources must do their own selection, reshape,
and float conversion. Dataset classes still concatenate numeric fields as described above.
There is no binding-mode parameter.

`forward(self, data: Dict[str, torch.Tensor])` belongs to the hand-written
`FederatedModel` API; builders expect named tensor arguments.

## A model off the shelf

A plan is compiled with `torch.jit.script`, and script cannot read a model written for eager
PyTorch: `**kwargs`, `set[str] | list[str] | None` annotations and a dataclass return all stop
it. Hand it over traced instead — `net=` takes a traced module, and a trace keeps the argument
names, so the columns still bind by name:

```python
from transformers import BertConfig, BertForSequenceClassification

cfg = BertConfig.from_pretrained("bert-base-uncased", num_labels=2, return_dict=False)
bert = BertForSequenceClassification.from_pretrained("bert-base-uncased", config=cfg).train()
example = (torch.zeros(1, 128, dtype=torch.long), torch.ones(1, 128, dtype=torch.long))

plan = ifed.build_train(net=torch.jit.trace(bert, example), source=src,
                        target="label", loss=ifed.Loss.cross_entropy)
```

`input_ids` and `attention_mask` bind to the columns of exactly those names, which the `src` in
[Text](#text) below returns. The weights it was pretrained with travel inside `model.pt`, and its
own parameter names come back in `state.params`. Three things a trace demands:

- `return_dict=False`, so the output is a tuple. The first element is read as the prediction; a
  traced dict output is refused.
- Trace in the mode you train in. `train()` keeps dropout on, `eval()` bakes it off.
- Only the arguments you trace with exist afterwards, and Python control flow is baked as it ran.
- A trace bakes the device it ran on into its constants, and no `.to()` moves them: trace on the
  device the agents will train on, and pass `gpu: false` when that is the CPU.

## Text

A tokenizer is state, and `build_train` has no `__init__` to keep it in — so the source keeps it.
`source=` takes an `ifed.Source` **instance** whose `forward` is the `source()`: it becomes the
model's `src` submodule, so the `tokenizer.json` it loaded is baked into `model.pt` and travels
to every agent. No second artifact ships, and the agent needs no tokenizer library of its own.

```python
class Reviews(ifed.Dataset):
  text  = String()
  note  = String()
  label = Integer()


class Text(ifed.Source):
  def __init__(self, path: str, max_len: int):
    super().__init__()
    self.tok = ifed.Tokenizer.from_file(path, max_len)

  def forward(self, data: Reviews) -> Rows:
    input_ids, attention_mask = data.text.tokenize(self.tok)
    return {"input_ids": input_ids, "attention_mask": attention_mask,
            "label": data.label.tensor()}


src = Text(str(Path(__file__).with_name("tokenizer.json")), 128)
plan = ifed.build_train(net=TextNet(src.tok.vocab_size(), src.tok.pad_id()), source=src,
                        target="label", loss=ifed.Loss.cross_entropy)
```

`forward` is read exactly as a free `source()` is: its annotations name the datasets, `self`
aside, and it returns one tensor per column. Nothing is tokenized on your behalf — `note` is a
second `String()` field and `forward` simply does not read it. In exchange the column names are
yours, so a stock `forward(input_ids, attention_mask)` binds to them exactly, and sizing the
embedding reads the tokenizer the source already holds instead of loading it twice.

`__init__` runs where you construct the module, like `net=`'s does. In a compiled plan that is
while the plan's module body runs, and the loader runs it with the plan directory as the working
directory, so a plain relative path there finds the plan's own files. Build the plan yourself —
a script, a session — and the working directory is wherever you started, so the
`Path(__file__)` above is what makes one line right in both.

`ifed.Source` subclasses `torch.nn.Module` and adds nothing to it. `source=` requires it, so
which of the two roles a module plays is written down: a module subclassing `nn.Module`
directly is refused, and the message tells you to write `class Text(ifed.Source)`.

Anything else the module holds rides along the same way — a vocabulary, a category map, a list of
thresholds, an ordinary CPU tensor attribute. What that costs:

- It ships to every agent inside `model.pt`. A 5 MB tokenizer is nothing; a 500 MB table is a
  download per agent per round.
- Its parameters are never trained — `net=` is what trains and travels — so a `requires_grad`
  parameter on the source is refused at build time, and the message points at `net=`.
- State an agent mutates during a round stays there: never aggregated, never sent back. A
  counter on the source counts one agent's rows.
- `source()` always runs in eval mode and under no-grad, so a dropout or BatchNorm layer there
  would never see train mode. Keep those in `net=`.
- The source carries preprocessing state; network layers belong in `net=`. Its dataset views
  stay on CPU, including on GPU agents and in `plan.loss`. Store tensor state as ordinary CPU
  attributes, such as `self.scale = torch.tensor([[2.0]], device="cpu")`: these ship in `model.pt`
  but are absent from `state_dict()` and stay on CPU when the model moves to a GPU. Registered
  buffers and parameters move with the model and can cause a device mismatch with the views.

See the [CPU tensor state example](../../docs/tasks/pytorch/sdk-reference.md#cpu-tensor-state)
for a complete `build_train` plan. The same convention applies to `ifed.Mapper`.

Also refused: a scripted or traced source — its annotations are gone by then and a trace could
never run over a dataset view, so only `net=` takes a traced module — the same object as `net=`,
a `forward` returning anything but `Rows`, and a `forward` annotating no `Dataset`.

A free `source()` stays the shape for a stateless transform: compute a column, join two datasets.
It names its own columns the same way and cannot be handed a tokenizer.

## How a score reduces

`evaluate` returns `{name: value}`. Every name it records is registered once on the
accumulator, and that registration is what says how the score is pooled — inside one agent
and then across agents:

```python
metrics = Metrics().register(
  avg=["acc"], sum=["hits"], max=["petal"], histogram={"classes": [0.0, 1.0, 2.0, 3.0]},
)
```

An unregistered name raises: nothing guesses a reduction on your behalf. `avg=` is a
row-weighted average; `register(avg=[...], weighted=False)` gives every agent one vote
instead of one per row. One `register()` call takes every kind.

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
class. Whatever the strategy returns from `init`/`finalize` is what `task.result()` hands back —
including the raw aggregate, which is how [Client-Side
Optimizer](../pytorch-client-optimizer/README.md) gets gradients out to a `torch.optim` of its own.

## Rounds that do not train

`build_train` has two siblings, assembled out of the same parts:

- `ifed.build_evaluate` — the same `net=` and `source=`, plus a required `evaluate=`: every agent
  scores the weights `net=` baked into `model.pt` and nothing trains. No holdout is drawn, no
  parameters cross the wire, and only the pooled metrics come back, so the default strategy is
  `MetricAgg()` rather than `FedAvg()`.
- `ifed.build_collect` — `map=` and `reduce=`, with no net and no loss: `map(raw: MyDataset) ->
  MyStats` runs on each agent, and `reduce(states: List[MyStats]) -> MyServerState` produces the
  final server state.

Both keywords, plus `ifed.Mapper`, `ifed.Reducer` and `MetricAgg`:
[SDK reference — plan builders](../../docs/tasks/pytorch/sdk-reference.md#plan-builders).

## Running

```bash
./setup.sh                       # download iris.parquet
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
- [Off-the-Shelf Encoder](../pytorch-text-session/README.md) — a traced HF encoder, tokenized text, stepped by a session.
- [Client-Side Optimizer](../pytorch-client-optimizer/README.md) — a strategy that returns gradients, stepped by the client.
- [PyTorch model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `source()`/`forward()`/`loss()`.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
