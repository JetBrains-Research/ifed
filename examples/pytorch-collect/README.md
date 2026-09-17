# Federated statistics with `build_collect`

[IFED](../../README.md) / [Docs](../../docs/README.md) / [Examples](../../docs/examples/README.md) / pytorch-collect

Measure data you cannot see. Every agent reads its own rows and reports numbers; the server
reduces those reports into one result. No model, no gradients, no weights on the wire.

What stays on the agent is whatever `map` leaves behind: nothing checks that it returns
aggregates, so a `map` that returns rows ships rows. Keeping the data private is the shape you
give `map`, not a guarantee the round makes.

```python
plan = ifed.build_collect(map=ColumnStats(CLASSES), reduce=reduce)
```

That is the whole plan. `map` runs on each agent, `reduce` runs once on the server, and what
`reduce` returns *is* the final state — there is no finalize step after it, so this script
saves `scale.json` itself.

## Running

```bash
./setup.sh                  # downloads iris.parquet
uv run python iris.py local # measure this machine's parquet as two agents
```

Output:

```
rows: 300
  petal_length: mean=3.759 range=[1.0, 6.9]
  petal_width: mean=1.199 range=[0.1, 2.5]
  sepal_length: mean=5.843 range=[4.3, 7.9]
  sepal_width: mean=3.054 range=[2.0, 4.4]
classes: {'setosa': 100.0, 'versicolor': 100.0, 'virginica': 100.0}
wrote scale.json
```

Two agents each hold the same 150-row file, so every count is doubled.

Against a cluster: `uv run python iris.py stgn`, or `./run.sh stgn`.

## The two halves

**`map` runs on the agent.** It takes one dataset view and returns a NamedTuple of your own:

```python
class Stats(NamedTuple):
  rows: int
  sums: Dict[str, float]
  ...
```

A plain function is enough when the work needs no state:

```python
def my_map(raw: Iris) -> Stats:
  return Stats(rows=raw.len(), sums={"sepal_length": float(raw.sepal_length.tensor().sum().item())})
```

This example uses an `ifed.Mapper` instead, because it needs to know *which* columns to measure
and *what* the class labels are called. State built in `__init__` is baked into `model.pt` and
travels to every agent:

```python
class ColumnStats(ifed.Mapper):
  columns: List[str]
  classes: List[str]

  def __init__(self, classes: List[str]):
    super().__init__()
    self.columns = [f.name for f in Iris.schema if f.dtype.startswith("float")]
    self.classes = classes

  def forward(self, raw: Iris) -> Stats:
    ...
```

`forward` is what `map` calls. A vocabulary, a lookup table or a tokenizer goes in the same
place.

**`reduce` runs on the server.** It takes the list of what the agents reported and returns the
final state — ordinary Python, no TorchScript:

```python
def reduce(states: List[Stats]) -> Scale:
  rows = sum(s.rows for s in states)
  ...
  return Scale(rows=rows, means=..., lows=..., highs=..., classes=...)
```

An `ifed.Reducer` instance works here too when the reduction needs state of its own, and its
optional `def init(self) -> Scale` names the starting state instead of having it derived.

## State classes

Both NamedTuples get an empty starting value derived field by field from their annotations.
`int`, `float`, `bool`, `str`, `Dict[...]`, `List[...]` and `Optional[...]` all derive.

A `torch.Tensor` field is fine on the **agent's** stats class — nothing reads the empty one.
On the **server-state** class it is refused, because that value is the state the task uploads
for round one and no shape can be guessed; give the `Reducer` an `init()` there. `reduce` is
never handed it: each round's return replaces the state, so it is not an accumulator.

## What a collecting round does not have

| | |
|---|---|
| `net=` | nothing is trained |
| `loss=` | no gradient is taken |
| `source=` | `map` reads the dataset directly |
| metrics | `reduce`'s return value is the result |
| a finalize step | `reduce` already returned the final state |

## Why measure first

Feature scaling, class balance and vocabularies are all facts about data held by agents you
cannot query. Collect them in one round, then feed them into the plan that trains — see
[pytorch-builder](../pytorch-builder/README.md) for the training side.
