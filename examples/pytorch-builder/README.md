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
| `source=` a function or an `ifed.Source` | `data.tensors()`, when a column has to be computed, two datasets joined, or the transform holds data of its own |
| `target=` / `features=` | the columns picked by declaration order |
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

`forward`'s own signature decides. Both shapes an `nn.Module` off the shelf has are filled, and
the net is never wrapped in anything you have to write.

**One parameter** — vision and tabular models. The columns `features=` names are flattened and
cat'd into one float tensor:

```python
def forward(self, x: torch.Tensor) -> torch.Tensor: ...
```

**Named parameters** — text models. Each one reads the column of its own name, so a model
written for `input_ids, attention_mask` runs as it is:

```python
def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor: ...
```

Nothing is cat'd and nothing is cast: each column arrives with its own shape and dtype. A
parameter reads the column of exactly its own name, or none — so `source()` is what has to name
its columns `input_ids` and `attention_mask`. However many parameters the net has, all are filled.

With `source=` a `Dataset` class the columns are known here, so parameters are filled from the
front, filling stops at the first one that names no column, and a parameter left unfilled keeps
its default. With a `source()` of your own the names are not knowable, so every parameter is
bound to the column of its own name unchecked: `forward(self, input_ids, token_type_ids=None)`
binds both, the default never applies, and reading `token_type_ids` fails mid-round unless
`source()` returns that column too. Declare only the parameters the source supplies.

Naming the columns is the second shape's own job, so `features=` is an error with it, and a
parameter named after the target is refused — that column is the label.

The two shapes are told apart by whether the names match, not by how many there are — except at
one parameter, where they cannot be told apart at all. With `source=` a `Dataset` class the
columns are the fields, so a lone parameter naming a field reads that field. With a `source()`
of your own — a function or a module — the column names are unknowable here, so a lone parameter
is the cat'd tensor, and one that names a numeric field of the dataset is refused outright rather
than guessed. A net that wants one column takes a second parameter and ignores it in the body:

```python
def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor:
  return self.fc(self.emb(input_ids).mean(dim=1))   # the mask column exists, the body skips it
```

`features=` is not the way out for token ids: the cat'd tensor is `.float()`, so int64 ids named
there build fine and then reach `nn.Embedding` as floats mid-round. It names float columns only.

`forward(self, data: Dict[str, torch.Tensor])` is not a third shape: it is
[`FederatedModel`](../../docs/tasks/pytorch/model.md)'s own contract, no library ships it, and
`build_train` refuses it. Write that model by hand.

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
