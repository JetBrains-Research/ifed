# Write a custom agent model

[Docs](../../README.md) / [PyTorch](README.md) / Custom models

Use `FederatedModel` when you need to control the agent lifecycle or define custom state. For ordinary training, evaluation and collection, prefer [builders](reference/builders.md).

## A counter that accumulates across iterations

Unlike `build_collect`, whose result replaces each iteration's state, this plan adds the new row count to the previous total. Save it as `custom_counter.py` in a project with the SDK and run `uv run python custom_counter.py`:

```python
from typing import Dict, List, NamedTuple, Tuple
import torch
import ifed


class Iris(ifed.Dataset):
    sepal_length = ifed.Float()


class Count(NamedTuple):
    rows: int


class Counter(ifed.FederatedModel):
    def __init__(self):
        super().__init__(flow=ifed.Flow.Collect())
        self.rows = 0

    def load(self, state: Count) -> None:
        self.rows = 0

    def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
        self.rows = iris.len()
        output: Dict[str, torch.Tensor] = {}
        return output

    def dump(self) -> Count:
        return Count(self.rows)


def init() -> Count:
    return Count(0)


def prepare(state: Count) -> Tuple[Count, Count]:
    return Count(0), state


def aggregate(states: List[Count]) -> Count:
    if any(state.rows < 0 for state in states):
        raise ValueError("Negative row count")
    return Count(sum(state.rows for state in states))


def finalize(aggr: Count, previous: Count) -> Count:
    return Count(previous.rows + aggr.rows)


plan = ifed.Plan(model=Counter, init=init, prepare=prepare,
                 aggregate=aggregate, finalize=finalize)
store = ifed.LocalDatastore(datasets=[
    Iris.from_columns(sepal_length=[5.0, 6.0]),
    Iris.from_columns(sepal_length=[7.0]),
])
with ifed.submit(plan, store, iterations=2) as task:
    print(task.result())
```

The result is `Count(rows=6)`: three input rows were counted in each of two iterations. The same state type serves several roles here; you can use distinct types when those values differ.

## Model contract

`load` receives the state sent to the agent; `source` reads its datasets; `dump` returns the contribution. Annotate dataset arguments, state inputs and outputs so IFED can validate them.

`Flow.Collect` defines no forward/loss/evaluate methods. Training additionally defines `forward(data)`, `loss(output, data)` and optionally `evaluate(output, data, ctx)`; evaluation-only defines forward/evaluate. These methods compile to TorchScript. See [model reference](reference/custom-models.md).

For parameter-based custom models, use `load_params` and `dump_params` in the corresponding methods. The model's state type must agree with the aggregate input type. Use [custom callbacks](server-callbacks.md) to decide what crosses the agent boundary and what stays on the server.
