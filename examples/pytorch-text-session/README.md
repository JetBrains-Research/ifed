# Off-the-Shelf Encoder

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Off-the-Shelf Encoder

`reviews.py` federates a stock Hugging Face `BertForSequenceClassification` over raw text and
drives it with `ifed.session()`: one iteration per `step()`, two of them, with the held-out
accuracy read off every state that comes back. Nothing about the model is ours — no subclass, no wrapper, no `forward()` written by
hand. The plan comes from `ifed.build_train()`, so there is no `source()` and no server phase
either.

The two halves it joins are [Text Classification](../pytorch-text-classification/README.md),
which tokenizes inside a hand-written plan, and [Manual Iterations](../pytorch-session/README.md),
which owns the loop but trains on numbers.

## What This Demonstrates

- **`net=` a traced HF model** — `torch.jit.script` cannot read HF code, so the model arrives traced
- **`tokenizer=`** — `tokenizer.json` is baked into `model.pt`, so agents tokenize with no Python
- **`features_emb=["text"]`** — one of the two `String()` fields is tokenized, and `note` is left alone
- **`ifed.session(plan, datastore)`** — the client owns the loop, and reads a metric off every state
- **`Reviews.from_rows`** — a local run trains on the rows written in `reviews.py`, with no data file

## Three things to know

- **The parameter names are the whole integration.** A trace keeps its argument names, so BERT's
  own `forward(input_ids, attention_mask)` is read off `net.forward.schema` and each name finds
  the column of its own name — `input_ids` matches the `text_input_ids` that tokenizing the `text`
  field produced. `features_emb=["text"]` is what keeps that unambiguous: tokenize `note` too and
  `input_ids` would match two columns and be refused.
- **A trace bakes the device it ran on.** HF builds its attention mask with
  `torch.tensor(0.0, device=mask.device)`, and a trace stores that device as a constant that
  `model.to(...)` will not move. So the trace has to run where the training will:
  `detect_device()` for a local run, `cpu` for a remote one — which is also why the datastore
  passes `gpu=False`.
- **The loop is the schedule.** Accuracy arrives on the state each `step()` returns, so the client
  reads it as the run goes. `ITERATIONS` is two here to keep the example quick; a rule the client
  decides on — "step again while accuracy climbs" — is written in this loop, not in the task.

```python
with ifed.session(build(device), store) as run:
  state = None
  for _ in range(ITERATIONS):
    state = run.step(state)
    acc = state.metrics.after_train("acc")
    print(f"iteration {run.iteration}: round={state.round}, acc={acc:.3f}")
```

## The model

`encoder()` builds it from a `BertConfig` — 2 layers, hidden size 32, the tokenizer's own vocab —
so the example downloads nothing and stays a few thousand parameters. A pretrained one works the
same way:

```python
bert = BertForSequenceClassification.from_pretrained("bert-base-uncased", num_labels=2)
```

Its weights then travel inside `model.pt`, and its own parameter names come back in
`state.params`. Two things the trace needs either way: `cfg.return_dict = False`, because element
0 of a tuple is read as the prediction and a dict output is refused, and tracing in the mode you
train in — `train()` here, so dropout stays on.

## The tokenizer

The script loads it, because sizing the embedding needs `vocab_size()` and `pad_id()`:

```python
tok = ifed.Tokenizer.from_file(".../tokenizer.json", max_len=MAX_LEN)
```

Passing the same object to `build_train(tokenizer=tok)` is what bakes the file into `model.pt`.
There is no second artifact to ship and no tokenizer dependency on the agent.

## The data

`rows()` in `reviews.py` is the dataset: 16 sentences, eight positive and eight negative. Every
word is one of the 44 tokens in `tokenizer.json`, so nothing lands on `[UNK]`. `holdout=0.5`
keeps eight of them out of training each round, which is enough to watch the loop climb and
stop, not a measurement of generalization — the sentences repeat words, so a held-out one is
close to something training saw.

A local run passes those rows straight to the player:

```python
reviews = Reviews.from_rows(rows())                   # one {field: value} dict per record
store = ifed.LocalDatastore(datasets=[reviews, reviews])
```

A column's type comes from its first value, so `text` and `note` arrive as text and are
tokenized exactly as a parquet's string columns would be. The rows are checked against the
fields `Reviews` declares as they are handed over. `Reviews.from_parquet(path)` is the
alternative and mixes freely with it — one dataset from a file, another from the script.

A simulated agent holds its own copy, and takes it in the datastore spec `ifed agent` reads —
rows included, under `values:`. That is `datastore.yaml`, the same sixteen sentences written as
rows, so the example ships no data file at all:

```yaml
- name: Reviews
  schema:
    text: string
    note: string
    label: int64
  values:
    - {"text": "this movie was great and i loved it", "note": "not tokenized", "label": 1}
```

`schema:` is required with `values:`, and it is what the driver matches against the plan's
`Reviews` class. `path:` and `url:` are the other two sources a spec can name; a real agent uses
those, because its data is its own and never travels in a config.

## Setup

```bash
uv sync
```

The first federated `ifed.session()` opens a Google device-flow prompt and caches the credentials
in `~/.ifed/credentials.json`, the same file the `ifed` CLI uses. A local run needs no credentials.

## Running

```bash
uv run python reviews.py local   # this process, over the rows in the script
uv run python reviews.py         # prod
uv run python reviews.py stgn
IFED_SERVER=stgn uv run python reviews.py
```

A local run prints one line per iteration:

```
tracing on mps
iteration 1: round=1, acc=0.375
iteration 2: round=2, acc=0.500
```

Accuracy is low after two iterations, and it moves unevenly — the holdout is drawn fresh each
round. Raise `ITERATIONS` to watch it climb to 1.000, which takes four to six iterations.

## Checking the example still runs

```bash
./run.sh test           # LocalDatastore: this process, no server, no agents
./run.sh simulation     # local `ifed server` + two `ifed agent` processes, no cluster
./run.sh stgn           # a real server ('prod' or a base URL also work); needs credentials
```

`test` steps in this process over the rows in the script: the same compile, the same
tokenization and the same prepare/train/aggregate/finalize loop, with no data file, no driver,
no assigner and no agent processes. `simulation` is a real client-driven task — a real driver
parking between iterations, two real agents each building a datastore from `datastore.yaml`, and
every intermediate state downloaded by the script.

A local target (`test`, `simulation`, `docker`) prefers this checkout over the published packages
and falls back when it has nothing built: `run.sh` installs from `engine/pytorch/python/dist` if
wheels are there, and uses `engine/pytorch/agent/build/native-libs` as the bridge if that directory
exists. A remote target always installs the published packages, so it exercises them the way a
consumer's install does.

## See also

- [Builder](../pytorch-builder/README.md) — every `build_train` keyword, and what a traced net demands.
- [Text Classification](../pytorch-text-classification/README.md) — the same tokenization in a hand-written `FederatedModel`.
- [Manual Iterations](../pytorch-session/README.md) — `ifed.session()` with a stopping rule on the weights.
- [Client-Side Optimizer](../pytorch-client-optimizer/README.md) — a session whose `step()` returns gradients.
- [Client-driven tasks](../../docs/dev/client-driven-tasks.md) — the HTTP contract underneath.
