# Client-Side Optimizer

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Client-Side Optimizer

`iris.py` moves the optimizer out of the server. The strategy is FedSGD without its step, so
each `step()` returns the **averaged gradient**; a plain `torch.optim.Adam` in this script
applies it and hands the new weights to the next iteration.

Nothing new is generated for this: `Gradients` is a four-line subclass of the shipped `FedSgd`,
and the loop is the same [`ifed.session()`](../pytorch-session/README.md) loop.

## What This Demonstrates

- **`step()` returning gradients** — `finalize` passes the aggregate through instead of stepping it
- **The optimizer on the client** — any `torch.optim`, any scheduler, moments that never leave here
- **Feeding a state back** — `step(state)` uploads the weights this script just computed
- **`FedSgd` as a base** — `optimizer=None` is what makes agents send raw gradients

## The two halves

`FedSgd` already asks the agents for gradients: it sets `optimizer=None`, so an agent runs no
optimizer, accumulates over its batches and sends the raw gradient in the params slot. Only its
`finalize` applies a step, and that is the one method to drop:

```python
class Gradients(FedSgd):
  def finalize(self, aggr_state: AggrState, inter_state: InterState) -> ServerState:
    return ServerState(params=aggr_state.params, round=inter_state.round + 1,
                       metrics=aggr_state.metrics)
```

The client owns the rest. `params` is a wire slot, not a promise about content: gradients travel
out in it, and stepped weights travel back in.

```python
weights = {name: p.detach().clone().requires_grad_(True) for name, p in net.named_parameters()}
optimizer = torch.optim.Adam(list(weights.values()), lr=0.1)

state = run.step(state)                       # state.params are gradients
for name, tensor in weights.items():
  tensor.grad = state.params[name]
optimizer.step()                              # the moments live in this process
state = ServerState(params={n: t.detach().clone() for n, t in weights.items()},
                    round=state.round, metrics=state.metrics)
```

`build_train` seeds round zero from the same `net=` this script holds, so both sides start on
equal weights without passing anything.

## What it buys

The server never holds the optimizer, so the schedule is yours: swap Adam for LBFGS, decay the
learning rate on a metric, clip the gradient, skip a bad round, or keep two candidate weight
sets and try both. The moments and the weights stay in this process; the agents only ever see
the weights an iteration is trained from.

The price is one optimizer step per federated round. That is real FedSGD, and it is why the
`source()` here scales the four Iris columns — with one step per round, feature scale decides
how many rounds it takes.

## The numbers

`acc` is measured on a fresh 25% holdout each round, with the weights that round was handed,
so it reports the state *before* the step that follows it. `|grad|` is the norm of what came
back — it shrinks as the loop converges, which is the direct signal that the aggregate is a
gradient and not a weight.

## Setup

```bash
./setup.sh          # uv sync, and download iris.parquet
```

The first federated `ifed.session()` opens a Google device-flow prompt and caches the credentials
in `~/.ifed/credentials.json`, the same file the `ifed` CLI uses. A local run needs no credentials.

## Running

```bash
uv run python iris.py local      # this process, over iris.parquet
uv run python iris.py            # prod
uv run python iris.py stgn
IFED_SERVER=stgn uv run python iris.py
```

```
iteration 1: acc=0.303, |grad|=0.1721
iteration 2: acc=0.395, |grad|=0.2612
iteration 3: acc=0.461, |grad|=0.6064
iteration 4: acc=0.684, |grad|=0.3433
iteration 5: acc=0.605, |grad|=0.4174
iteration 6: acc=0.684, |grad|=0.4826
iteration 7: acc=0.632, |grad|=0.1928
iteration 8: acc=0.947, |grad|=0.2478
done: held-out accuracy reached 90%
the trained model is here, not on the server: 4 tensors
```

The last line is the point: the task ends holding gradients, and the trained weights are the
ones this script stepped.

## Checking the example still runs

```bash
./setup.sh              # uv sync, and download iris.parquet
./run.sh test           # LocalDatastore: this process, no server, no agents
./run.sh simulation     # local `ifed server` + two `ifed agent` processes, no cluster
./run.sh stgn           # a real server ('prod' or a base URL also work); needs credentials
```

`test` steps in this process: the same compile and the same prepare/train/aggregate/finalize
loop, with no driver, no assigner and no agent processes. `simulation` is a real client-driven
task — a real driver parking between iterations, two real agents reading `datastore.yaml`, and
every gradient downloaded and every weight uploaded by this script.

Both scripts prefer this checkout over the published packages, and fall back when it has nothing
built: `setup.sh` installs from `engine/pytorch/python/dist` if wheels are there, and `run.sh`
uses `engine/pytorch/agent/build/native-libs` as the bridge if that directory exists.

## See also

- [Manual Iterations](../pytorch-session/README.md) — the same client-driven loop with the server stepping.
- [Builder](../pytorch-builder/README.md) — every `build_train` keyword, and strategies as a whole.
- [Off-the-Shelf Encoder](../pytorch-text-session/README.md) — a traced HF model and native tokenization in a session.
- [Aggregation](../../docs/features/aggregation.md) — what the server does with what the agents send.
