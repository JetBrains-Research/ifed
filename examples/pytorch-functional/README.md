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
| `task.yaml` (population, cardinality, iterations) | split: the cohort on the scope (D19), the computation on `new_task` |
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

## Where the train/eval split lives

`eval_frac` holds out that fraction of **each agent's own rows** for evaluation; the
remaining `1 - eval_frac` trains. `eval_stage` is a bitmask, so stages **compose**:
`main.py` uses `BEFORE_TRAIN | AFTER_TRAIN` to measure the round from both ends.

That composition is also why the loop can print a delta, because **metric keys carry
the stage they were measured at**. `_stage_prefix` (`metrics.py:27-36`) prepends
`before_train_` / `after_epoch_{i}_` / `after_train_`, so there is no bare `accuracy`
key — it is `after_train_accuracy`, and with the composed bitmask you also get
`before_train_accuracy`. The shipped `pytorch-generator` example hard-codes the same
constant (`FINAL_STAGE = "after_train_"`, `plan.py:28`).

This is easy to get wrong: an earlier draft of this file read `metrics['accuracy']`,
which never exists.

In the class form you write it out as
`Flow.Train(evaluate=ifed.TrainEvaluate(stage=..., dataset_frac=0.2))`, and forgetting
it fails silently: `evaluate()` is never called, no metrics are produced, and the
failure surfaces as a `KeyError` in whatever reads them. An earlier draft of this
file had exactly that bug.

**D13 removes the trap** without making the default depend on the model's shape.
`eval_frac` defaults to `0` — train only — and setting it is how evaluation is asked
for. The two are then required to agree: `eval_frac > 0` on a model with neither
`metrics=` nor `evaluate=` is a generation-time error, and declaring `metrics=` with
`eval_frac=0` is the same mistake from the other side, since the accumulator is only
ever fed from inside `evaluate()`. Either way the plan is rejected instead of quietly
collecting nothing.

## Three gaps this example exposed

Writing it at full stretch surfaced three things the design did not provide. One
has since been **accepted into the design as D12** — the optional `evaluate=` hook,
now §4.4 — and is no longer marked in `main.py`. The remaining two are still
`PROPOSED`.

1. **`new_task` cannot express what `task.yaml` carried.** The table above lists
   dropping `task.yaml` as a win, but that only holds if `new_task` accepts the
   same settings. Comparing `TaskSpec` (`tool/src/main/kotlin/TaskSpec.kt:6-37`)
   against the §4.3 signature, three groups have nowhere to go:

   - **per-dataset availability policy** — `datasets: [{name, minCount, slice,
     version, alias}]`. Mostly a non-issue: which datasets a task consumes is
     inferred from the `Dataset` annotations on `source` (D15), and `TaskRunCmd`
     already derives `DataAvailabilityPolicy(name, null, 1, fields, null)` when
     `task.yaml` omits the block. Only a non-default `minCount`/`slice`/`version`
     has to be stated, and that override sits on the **scope**, not `new_task` —
     it describes the data landscape rather than one task.
   - **agent requirements** — `gpu`, `gpuMemoryMb`, `gpuName`, `cpuCount`,
     `memoryMb`, `diskAvailableMb`, `sandboxHeapMb`, `os`, `arch`,
     `engineVersion`, `runtimeVersion`. These stay per-task: they say what *this*
     computation needs, not what the fleet looks like.
   - **metrics backend** — `metrics: {backend, project}`, which selects Trackio.
     Deliberately left out of the example for now: gap 2 means the functional form
     cannot call `push_metrics()` anyway, so configuring a backend would promise
     something that does not work.

   `iterations` and `init` are genuine deletions: the client loop replaces the
   first, and `model.init_state()` the second. `assign_separation` survives as a
   plain `int` — `AssignSeparationPolicy` has exactly one field
   (`common/types/.../PolicyTypes.kt:15-17`), so the wrapper carried no
   information.

2. **No server-side access to pooled metrics.** The user's `aggregate` receives
   `(agent_states, weights)` — state dicts only (§4.2, D7). So the functional
   form cannot call `classification_metrics()`, cannot derive anything from the
   pooled bundle, and **cannot call `ifed.server.push_metrics()`** — which is how
   `../pytorch-trackio-metrics` streams a round to Trackio. Either the generator
   has to do all of it, or a callback needs to see the bundle.

3. **No accessor for the initial state.** Under FedSGD the loop needs the weights
   locally to descend on, but `iterate_next` returns *gradients*, so the client
   never receives weights at all. Seeding with `state = None` — as design §4.3
   originally had it — cannot work in this mode: the client would have nothing to
   apply the gradients to. `main.py` proposes **`model.init_state()`**.

   It belongs on `FunctionalModel` because that is where the value already is: the
   model holds the module, so its parameters — pretrained ones included (§5.2) —
   exist the moment the model is declared. Nothing needs to be compiled and no task
   needs to exist. This is the smallest of the three gaps: an accessor for a value
   already in hand, not a missing capability.

The example works around (2) by consuming metrics client-side, which the design
does support: there is no per-iteration metrics channel on the wire, so metrics
ride inside the state struct (§7, D5/D8) and reach `iterate_next`. Early stopping
is therefore the client's decision, which reads well — but it is not a substitute
for pushing a round to a tracker as it happens.

## Scope vs task

The split is *which agents* against *what to compute* (D18/D19):

```python
with ifed.FederatedTaskScope(          # the cohort
        server=..., population="/hive", version="1.*",
        cardinality=2, assign_separation=1,
        requires=ifed.Requirements(gpu=False, memory_mb=512)) as scope:

    task = scope.new_task(             # the computation
        plan=plan, batch_size=8, optimizer=None,
        local_epochs=1, shuffle=True,
        eval_stage=..., eval_frac=0.2)
```

`LocalTaskScope` takes none of the cohort arguments — there are no agents to select —
and its `cardinality` is `len(datasets)`, which is why it cannot be asked for a number
of agents it has no data for.

Two consequences worth weighing: a cohort is now a *scope*, so N differently-sized
cohorts need N scopes rather than N tasks; and §6.2's compile cache therefore has to
sit above the scope, or those N cohorts would each recompile an identical plan.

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

`main.py` passes `optimizer=None` — FedSGD — because it is the case that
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

## The transform has to stay total

Everything above is a front end: `new_task` generates the class form and hands it to
the existing `compile_plan`. So each flat setting must reassemble into
`FederatedModel.__init__` — `optimizer`/`local_epochs`/`shuffle` into `Flow.Train`,
and `eval_stage`/`eval_frac` into its `TrainEvaluate` (§5.4).

Flattening works because **`eval_frac` carries the discriminator** (D17): `0` trains
without evaluating, `1` evaluates without training, anything between does both. No
`mode=` string and no `collect_only` flag — both would have re-created exactly what
removing the wrapper was meant to eliminate.

It is safe because `0` and `1` are the two values `dataset_frac` *forbids*
(`config.py:203`, `config.cpp:73`), so a sentinel can never be mistaken for a real
fraction. And `eval_frac=1` emits `Flow.Evaluate()` rather than `Flow.Train` with
`dataset_frac=1.0` — not the same thing, since
`train_records = max(1, num_records * (1 - dataset_frac))`
(`training_loop.cpp:202`) means a fraction of 1.0 still trains on one record.

`Flow.Collect` remains unsupported: it means "neither train nor evaluate", which no
fraction expresses.

Two rules the generator has to enforce itself, because nothing downstream will:
`optimizer=None` requires `local_epochs == 1` (`config.py:195`), and `eval_stage`
must be a bitmask in `1..7` (`config.cpp:69`).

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
