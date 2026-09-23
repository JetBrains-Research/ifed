# Collect statistics

[IFED](../../../README.md) / [Docs](../../README.md) / [PyTorch](README.md) / Collection

Use `build_collect` when you need a summary of distributed data. A map function computes a contribution on each agent; a reduce function combines the contributions into your result.

## Count rows and compute a mean

In a project with the [SDK installed](quickstart.md#install), save this as `collect.py` and run `uv run python collect.py`:

```python
from typing import List, NamedTuple
import math
import ifed


class Iris(ifed.Dataset):
    sepal_length = ifed.Float()


class Stats(NamedTuple):
    count: int
    total: float


class Summary(NamedTuple):
    count: int
    mean: float


def measure(iris: Iris) -> Stats:
    values = iris.sepal_length.tensor()
    return Stats(count=iris.len(), total=float(values.sum().item()))


def combine(parts: List[Stats]) -> Summary:
    if any(part.count < 0 or not math.isfinite(part.total) for part in parts):
        raise ValueError("Invalid count or total")
    count = sum(part.count for part in parts)
    total = sum(part.total for part in parts)
    if count == 0 or not math.isfinite(total):
        raise ValueError("Cannot compute a finite mean")
    return Summary(count=count, mean=total / count)


store = ifed.LocalDatastore(datasets=[
    Iris.from_columns(sepal_length=[5.0, 6.0]),
    Iris.from_columns(sepal_length=[7.0]),
])
plan = ifed.build_collect(map=measure, reduce=combine)
with ifed.submit(plan, store) as task:
    summary = task.result()
print(summary)
```

The output is `Summary(count=3, mean=6.0)`. Summing totals and counts gives the mean over all rows, even when agents have different row counts. Averaging their individual means would give the wrong answer here.

Only the column needed by this computation is declared. Each agent returns two numbers; the individual rows remain on the agent.

## Shape your result

The map function returns a typed `NamedTuple`. The reducer receives a list of those contributions and returns another typed state, which becomes the value of `task.result()`. It can be saved with ordinary Python code.

The map runs under TorchScript, so use supported tensor and column operations. The reducer runs in Python. Use `ifed.Mapper` or `ifed.Reducer` instances when these functions need configuration or state; see the [collection reference](reference/builders.md#build_collect).

## Keep contributions small and validate them

The reducer receives all contributions at once. Return compact summaries from agents, rather than their full datasets. Validate values in the reducer before using them: custom collection does not apply the training strategies' automatic contribution checks. The example rejects invalid counts and non-finite totals.

One iteration is the default. If you request several iterations, each reduction sees only that iteration's contributions and replaces the previous result. It does not add to the previous summary.

Next: the [collection example](../../../examples/pytorch-collect/README.md) computes feature ranges, means and class counts, then writes JSON. To use existing agent data, change to a [remote datastore](datasets.md#use-data-already-on-agents).
