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
| `tokenizer=` | no text; the `String()` fields become `<field>_input_ids` and `<field>_attention_mask` |
| `features_emb=` | every `String()` field; a list picks them, a dict also names their columns |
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
parameter also finds `<field>_<name>`, which is how `input_ids` matches the `text_input_ids` a
tokenized `text` field produces. Up to eight are filled.

Parameters are filled from the front, and filling stops at the first one that names no column,
so a model that ignores the mask needs no wrapper either — `forward(self, input_ids)` and
`forward(self, input_ids, token_type_ids=None)` both read the ids alone. A parameter left
unfilled keeps its default, which is why every optional Hugging Face argument works untouched.

The two shapes are told apart by whether the names match, not by how many there are: a lone
parameter that names a column reads that column, and a lone `forward(self, x)` gets the cat'd
tensor. With a `source()` of your own the keys are unknowable, so a lone parameter is always
the cat'd tensor there.

Naming the columns is the second shape's own job, so `features=` is an error with it, and a
parameter named after the target is refused — that column is the label.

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

plan = ifed.build_train(net=torch.jit.trace(bert, example), source=Reviews, tokenizer=tok,
                        target="label", loss=ifed.Loss.cross_entropy)
```

`input_ids` and `attention_mask` find `text_input_ids` and `text_attention_mask`, the weights it
was pretrained with travel inside `model.pt`, and its own parameter names come back in
`state.params`. Three things a trace demands:

- `return_dict=False`, so the output is a tuple. The first element is read as the prediction; a
  traced dict output is refused.
- Trace in the mode you train in. `train()` keeps dropout on, `eval()` bakes it off.
- Only the arguments you trace with exist afterwards, and Python control flow is baked as it ran.
- A trace bakes the device it ran on into its constants, and no `.to()` moves them: trace on the
  device the agents will train on, and pass `gpu: false` when that is the CPU.

## Text

The tokenizer is yours to load, because sizing the embedding needs `vocab_size()` and
`pad_id()`. Passing it to `build_train` is what bakes the `tokenizer.json` into `model.pt`.
There is no `source()` to write: every `String()` field of the dataset is tokenized into
`<field>_input_ids` and `<field>_attention_mask`, which a net declaring `input_ids,
attention_mask` picks up by name.

```python
class Reviews(ifed.Dataset):
  text  = String()
  label = Integer()

tok = ifed.Tokenizer.from_file("tokenizer.json", max_len=128)
plan = ifed.build_train(net=TextNet(tok.vocab_size(), tok.pad_id()), source=Reviews,
                        tokenizer=tok, target="label", loss=ifed.Loss.cross_entropy)
```

`features_emb=` picks which fields are tokenized when the dataset declares several, and fixes
the order they are done in:

```python
class Notes(ifed.Dataset):
  title = String()
  body  = String()
  label = Integer()

plan = ifed.build_train(net=BodyNet(), source=Notes, tokenizer=tok, features_emb=["body"],
                        target="label", loss=ifed.Loss.cross_entropy)
```

Only `body_input_ids` and `body_attention_mask` exist; `title` is never tokenized and costs
nothing. That is also what makes an off-the-shelf net work here: with both fields tokenized,
a parameter named plain `input_ids` matches two columns and is refused, and narrowing to one
field leaves exactly one match.

A dict is the other way there — it names the two columns a field becomes, so no field has to be
dropped:

| `features_emb=` | Columns |
|---|---|
| omitted | every `String()` field, in declaration order, as `<field>_input_ids` and `<field>_attention_mask` |
| `["body"]` | `body_input_ids`, `body_attention_mask` |
| `["body", "title"]` | both fields, and in that order |
| `("body",)` | the same as the list — a list or a tuple |
| `{"text": ("input_ids", "attention_mask")}` | those two names, as given |
| `{"body": ("b_ids", "b_mask")}` | `b_ids`, `b_mask` — the key is the field, the value is the pair |

So a stock `forward(input_ids, attention_mask)` binds either by narrowing to one field, or by
naming that field's columns after its parameters:

```python
plan = ifed.build_train(net=Stock(), source=Notes, tokenizer=tok, target="label",
                        loss=ifed.Loss.cross_entropy,
                        features_emb={"body": ("input_ids", "attention_mask"),
                                      "title": ("t_ids", "t_mask")})
```

A bare string, an empty list or dict, an unknown field, a numeric field, the same field twice,
an entry that is not two names, a column named after a field of the dataset, the same column
twice, a `source()` of your own and a missing `tokenizer=` are each refused, and the message
names the fix.

Write a `source()` instead to compute a column or join datasets. The tokenizer comes last,
annotated `ifed.Tokenizer`, and `features_emb=` does not apply — the function names its own
columns:

```python
def source(data: Reviews, tok: ifed.Tokenizer) -> Rows:
  input_ids, attention_mask = data.text.tokenize(tok)
  return {"input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor()}
```

The tokenizer.json path is read where `from_file` is called, so a relative one resolves against
the caller's directory.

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
class. Whatever the strategy returns from `init`/`finalize` is what `task.result()` hands back —
including the raw aggregate, which is how [Client-Side
Optimizer](../pytorch-client-optimizer/README.md) gets gradients out to a `torch.optim` of its own.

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
