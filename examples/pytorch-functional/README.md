# pytorch-functional — design preview, not runnable

[IFED](../../README.md) / [Examples](../README.md) / pytorch-functional

A **read-only sketch** of the proposed functional SDK
([design](../../docs/dev/functional-sdk-design.md)). `ifed.FunctionalModel`,
`ifed.Plan` and `ifed.LocalTaskScope` do not exist yet, so
[`main.py`](main.py) does not run and `./run.sh` reports `SKIP` in every
environment. It is here to make the shape reviewable before anything is built.

It is deliberately the same computation as
[`../pytorch-text-classification`](../pytorch-text-classification) — native
tokenizer, mean-pooled embedding classifier — so the two files can be read side
by side. `tokenizer.json` is copied from there for that reason.

## What the functional form drops

| Class form (`pytorch-text-classification/plan.py`) | Functional form |
|---|---|
| `AgentState`, `AggrState`, `ServerState`, `InterState` | generated |
| `load()` / `dump()` with `load_params`/`dump_params` | generated |
| `init()`, `prepare()` | defaulted |
| a `FederatedModel` subclass holding `source`/`forward`/`loss` | three free functions |
| `task.yaml` (population, cardinality, iterations) | arguments to `scope.new_task()` |
| `metrics={"_": 0.0}` placeholder, or hand-rolled accumulator buffers | `metrics=ifed.MulticlassMetrics(num_classes=2)` |

What stays is what carries information: the schema, the module, and the three
functions saying how a record becomes a batch, a batch becomes an output, and an
output becomes a loss.

## Tokenizer

The tokenizer is a `self.<attr>` on the user's module, not a parameter to
`FunctionalModel`. That is load-bearing: it is what makes the
`torch.classes.ifed.Tokenizer` custom-class swap fire, baking `tokenizer.json`
into `model.pt` via `def_pickle` (design §5.3). No Python runs at training time,
so the vocabulary has to travel inside the artifact. `source` reaches it as
`module.tok`, which is the only supported route.

This is also why the schema class survives: a `String` field means
`data.tensors()` is unusable (§3.2), so `source` must be written out.

## Two gaps this example exposed

Writing it at full stretch surfaced three things the design did not provide. One
has since been **accepted into the design as D12** — the optional `evaluate=` hook,
now §4.4 — and is no longer marked in `main.py`. The remaining two are still
`PROPOSED`.

1. **No server-side access to pooled metrics.** The user's `aggregate` receives
   `(agent_states, weights)` — state dicts only (§4.2, D7). So the functional
   form cannot call `classification_metrics()`, cannot derive anything from the
   pooled bundle, and **cannot call `ifed.server.push_metrics()`** — which is how
   `../pytorch-trackio-metrics` streams a round to Trackio. Either the generator
   has to do all of it, or a callback needs to see the bundle.

2. **No accessor for the initial state.** Under FedSGD the loop needs the weights
   locally to descend on, but `iterate_next` returns *gradients*, so the client
   never receives weights at all. Seeding with `state = None` — as design §4.3
   originally had it — cannot work in this mode: the client would have nothing to
   apply the gradients to. `main.py` proposes **`model.init_state()`**.

   It belongs on `FunctionalModel` because that is where the value already is: the
   model holds the module, so its parameters — pretrained ones included (§5.2) —
   exist the moment the model is declared. Nothing needs to be compiled and no task
   needs to exist. This is the smallest of the three gaps: an accessor for a value
   already in hand, not a missing capability.

The example works around (1) by consuming metrics client-side, which the design
does support: there is no per-iteration metrics channel on the wire, so metrics
ride inside the state struct (§7, D5/D8) and reach `iterate_next`. Early stopping
is therefore the client's decision, which reads well — but it is not a substitute
for pushing a round to a tracker as it happens.

## Execution modes

The same `main.py` runs in every environment; the only environment-dependent line
is which scope it opens (design §6.1). `./run.sh <env>` passes the environment
straight through.

| `./run.sh <env>` | scope | data comes from |
|---|---|---|
| `play` | `ifed.LocalTaskScope(datasets=[...])` | the client, in-process, no infrastructure |
| `docker` | `ifed.FederatedTaskScope(server="http://localhost:15080")` | agents in a local docker-compose stack |
| `stgn` | `ifed.FederatedTaskScope(server="https://stgn.ifed.jbf.app")` | deployed agents |
| `prod` | `ifed.FederatedTaskScope(server="https://ifed.jbf.app")` | deployed agents |
| `<url>` | `ifed.FederatedTaskScope(server="<url>")` | whatever that deployment's agents hold |
| `simulation` | — | not supported, reports `SKIP` |

Servers are written out as URLs. `stgn`/`prod` are aliases the *CLI* resolves
(`ServerAliases.kt:33-36`); a Python client has no reason to inherit that table.
The map is a set of shorthands, not a whitelist — any target that is not `play` is
passed through unchanged, so both `python main.py https://ifed.internal` and
`./run.sh https://ifed.internal` work. `run.sh` accepts anything matching
`http(s)://` and still rejects unknown bare words with exit `64`, so a typo'd
environment name cannot silently be treated as a hostname.

**There is no `simulation` mode.** `simulation` is not an endpoint — it is a flag
that makes `ifed task run` spawn a local stack instead of talking to one
(`ServerAliases.kt:43`), so there is nothing for `FederatedTaskScope` to point at.
`run.sh simulation` therefore reports `SKIP`, and the Makefile has no `simulate`
target. That leaves a real hole worth deciding on: `play` is in-process and
`docker` needs a compose stack, so there is no middle option where the SDK brings
up a full local stack by itself. §6.1's "make the local scope yield an endpoint"
alternative is exactly the shape that would fill it.

Only `play` needs the client to supply data, because there are no agents holding
any — which is why `LocalTaskScope` is the only scope taking `datasets=`.

Unlike every other example, this one is a client program rather than a task
directory, so the Makefile targets run `main.py <env>` instead of
`ifed task run .`. `run.sh` currently short-circuits to `SKIP` before reaching
them — flip `PREVIEW=false` in `run.sh` when the API exists; the dispatch under it
is already real.

## Why FedSGD is the headline

`main.py` uses `Flow.Train(optimizer=None)` — FedSGD — because it is the case that
justifies driving iterations by hand at all. With `optimizer=None`, `dump_params`
returns raw **gradients** rather than weights
(`engine/pytorch/python/sdk/src/ifed/__init__.py:44-47`), the server's `finalize`
passes them through unchanged, and the descent step happens in the client loop.
The learning-rate schedule and the momentum buffer live in the client, so they can
change between rounds without recompiling the plan.

That also makes it the case that legitimately supplies a `sourceState`: the client
produced the new weights, so the SDK uploads them. Contrast the local-optimizer
form, where agents return weights, the driver already holds the result, and the
loop body is `state, metrics = task.iterate_next()` with nothing on the wire.

One real constraint the example honours: `optimizer=None` requires
`local_epochs == 1`, enforced at `config.py:195` — accumulating gradients across
epochs with no `optimizer.step()` is meaningless.

## Other shape questions

- Is `source`/`forward`/`loss` as free functions taking `module` first better
  than methods on a class? The design passes `module` at the generated call site
  rather than declaring it on the generated method (§5.3).
- Server callbacks live in this file but run server-side after being spliced into
  the generated plan (§3.3). Is that surprising read top to bottom?
- `iterate_next()` with no argument continues; passing a state means "I changed
  it, upload it". Two behaviours on one call, or two names?
- `LocalTaskScope` vs `FederatedTaskScope` as a one-line swap (§6.1) — the design
  notes a stronger alternative where the local scope yields an endpoint and there
  is only one client type.

## Already settled

The instance-mode module seam has been prototyped and works, but only without the
`@torch.jit.interface` the design originally specified (§5.2). Generated
`load`/`dump` must fully unroll one statement per tensor: TorchScript requires
`getattr`'s name to be a string literal and offers no `named_parameters()`.
