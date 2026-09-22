# SDK reference

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [PyTorch](README.md) / SDK reference

Every public name in the `ifed` package, with a one-line description and a brief example. This is a lookup reference — for the concepts behind each piece, follow the links to the topic pages.

```python
from ifed import (
  Dataset, Float, Integer, Boolean, String, Categorical,
  FederatedModel, Flow, Optimizer, TrainEvaluate, EvalStage, EvalContext,
  Metrics, BinaryMetrics, MulticlassMetrics, RegressionMetrics, MetricsBundle,
  load_params, dump_params,
  aggregate_metrics, classification_metrics, multiclass_metrics, regression_metrics,
  weighted_fedavg,
)
from ifed.player import play, play_agent   # local testing only
```

Contents: [Model](#model) · [Plan builders](#plan-builders) · [Configuration](#configuration) · [Datasets](#datasets) · [Field descriptors](#field-descriptors) · [Columns](#columns) · [Tokenizer](#tokenizer) · [Parameters](#parameter-helpers) · [Metrics](#metrics) · [Server aggregation](#server-side-aggregation) · [Local testing](#local-testing)

Each method lists its parameters one per line, omitting `self`/`cls`. The types are shown in the signature; the bullets explain meaning.

---

## Model

### `FederatedModel`

Base class for every plan's model — subclass it instead of `nn.Module`. The SDK provides only the constructor; you implement the rest. See [model](model.md).

**`__init__(self, flow: Flow.Train | Flow.Evaluate | Flow.Collect, batch_size: int | None = None)`** — register the training config. Call from your subclass's `__init__`.

- `flow` — a `Flow.Train` / `Flow.Evaluate` / `Flow.Collect` instance.
- `batch_size` — batch size, or `None` for the whole `source()` output in one batch.

```python
class IrisClassifier(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.Sgd(lr=0.01)), batch_size=32)
    self.fc = nn.Linear(4, 3)
```

The methods below are **not** defined by the SDK — you implement them on your subclass. They form the agent-side contract the engine calls:

**`source(self, *datasets: Dataset) -> Dict[str, torch.Tensor]`** — turn raw `Dataset` objects into the training dict. Runs once per round, under `no_grad`, over the agent's full local data. See [transforming data](virtual-datasets.md).

- `*datasets` — the raw `Dataset` instances your plan declares, typed by annotation (e.g. `raw: Iris`); one positional parameter per dataset. Omit entirely for generator-style synthetic data.
- **Returns** — the training batch dict; its keys are yours to choose and are what `forward`/`loss`/`evaluate` index into.

```python
def source(self, iris: Iris) -> Dict[str, torch.Tensor]:
  return {"features": iris.floats().tensors(), "label": iris.species.tensor()}
```

**`forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor`** — forward pass on one batch dict. TorchScript-compiled.

- `data` — one batch as a `Dict[str, torch.Tensor]`, sliced from your `source()` output.

```python
def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return self.fc(data["features"])
```

**`loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor`** — training loss for one batch. TorchScript-compiled.

- `output` — the tensor returned by `forward()` for this batch.
- `data` — the same batch dict passed to `forward()`.

```python
def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return F.cross_entropy(output, data["label"].long())
```

**`evaluate(self, output: torch.Tensor, data: Dict[str, torch.Tensor], ctx: EvalContext) -> None`** — optional; required when `Flow.Train(evaluate=...)` or `Flow.Evaluate()` is set. Runs on the held-out split; feed an accumulator. See [metrics](metrics.md).

- `output` — the tensor returned by `forward()` on the held-out batch.
- `data` — the held-out batch dict.
- `ctx` — an `EvalContext(stage, epoch)`: `ctx.stage` is the `EvalStage` flag for this call (e.g. `AFTER_TRAIN`), `ctx.epoch` the epoch index (or `-1` when not epoch-scoped).

```python
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

**`load(self, state: AgentState) -> None`** — restore weights received from the server at the start of a round.

- `state` — the `AgentState` the server sent for this round (`state.params`, `state.metrics`).

```python
def load(self, state: AgentState) -> None:
  load_params(state.params)
```

**`dump(self) -> AgentState`** — export trained weights (and metrics) back to the server. Must be named `dump`, not `save`.

```python
def dump(self) -> AgentState:
  return AgentState(params=dump_params(), metrics=self.metrics.collect())
```

---

## Plan builders

Three entry points assemble a model and the four server phases into an `ifed.Plan` out of plain objects — an `nn.Module`, free functions, a strategy. Nothing subclasses `FederatedModel`, and none of the methods in [Model](#model) is written by hand. `ifed.submit(plan, datastore)` and `ifed.session(plan, datastore)` run what they return.

`ifed.submit(plan, datastore)` runs one iteration by default for every plan, including
hand-written models. Pass `iterations=N` to run more, or use `ifed.session` to step through
iterations yourself.

Remote SDK authentication is noninteractive. Before your first remote run, sign in
from a terminal with the CLI:

```bash
ifed login
```

Use an authorized Google account (`@jetbrains.com` for the hosted servers). The CLI
saves credentials in `~/.ifed/credentials.json`; the SDK reuses them and refreshes
expired ID tokens automatically. Run `ifed login` again to replace revoked credentials
or switch accounts. The same login works for production and staging.

The file also stores `client_id` and `client_secret`, so both clients refresh using
the OAuth client that issued the tokens. Run `ifed login` once after upgrading from
an older version whose credentials file lacks these fields. For CI, supply the
complete credentials file through your secret store.

Missing or rejected credentials raise `ifed.DriverError` with instructions to run
`ifed login`; the SDK never opens a login prompt or waits for a device code. Local
execution and unauthenticated endpoints require no credentials.

For remote tasks, `submit(..., cancel_on_exit=True)` (the default) cancels unfinished
work when `task.close()` is called or the `with` block exits, including on exceptions.
Use `cancel_on_exit=False` to leave the task running after closing the handle:

```python
with ifed.submit(plan, remote_store, iterations=100, cancel_on_exit=False) as task:
  task.wait(timeout=60)
```

If waiting times out, this stops waiting and leaves the remote task running.
`task.cancel()` always requests cancellation. Closing still removes local scratch files
unless `keep=True`; `keep` does not control cancellation. This option has no effect on
local execution. `ifed.session()` accepts the same `cancel_on_exit` option.

For remote managed tasks, `task.wait(timeout=seconds)` bounds the whole wait, including
status requests, retries, authentication, and polling sleeps. An expired deadline raises
`TimeoutError` without cancelling the task; call `wait()` again to continue waiting.
`timeout=0` returns immediately with `TimeoutError` without sending a request. `timeout`
and `poll` must be finite and nonnegative; omit `timeout` to wait without a deadline.
If the error exits a `with` block, the handle's `cancel_on_exit` policy still applies.

`submit()` and `session()` accept `progress="auto"` (the default), `True`, or `False`:

- `"auto"` shows a live card in Jupyter or a borderless Rich display on an interactive
  terminal's stderr. Redirected scripts and CI runs stay silent.
- `True` also emits changed-state lines to stderr in noninteractive environments.
- `False` disables the display.

The display shows the plan name, elapsed time, overall percentage, iteration, and all four
phases in that order, with the current phase highlighted and contribution counts beside
Federating. The continuous bar fills its own line below it. The completed summary preserves
the same field order through the iteration count, prefixed by a checkmark and omitting phases.
The task ID links to the workflow.
A slim bar uses the server's overall percentage for tasks with a fixed iteration count.
For sessions, it shows received/required contributions when available. Phases without
measurable progress show an activity bar. Remote task IDs and available workflow
and metrics links appear on a secondary line.
The percentage measures completed work units, not elapsed time. There is no time estimate.

Managed tasks update while `wait()` or `result()` is running. Sessions update during
active steps, including after a Future's `result(timeout=...)` stops waiting. No extra
polling or monitoring thread is created for progress. In Jupyter, one card is created in
the cell opening the handle and reused across its iterations. `display(task)` remains a
passive view of cached status. Display failures disable rendering without failing the task.

Terminal displays are active only during submission, waiting, result retrieval, or a session
step. Submission and attachment keep the display for up to 100 ms so an immediate wait or
result call can reuse it without clearing and restarting. Output printed during this brief
handoff appears above the display. Otherwise it releases the terminal; later calls start a
new display. Use `task.result()` to wait and download under one display, with the bar retained
through result retrieval and the final summary replacing it in place.
Calling `task.wait()` separately may leave its own completion summary. Simultaneous handles
share one live display; additional handles print changed-state lines above it. A terminal UI
timer refreshes the display between status polls, animating missed phases and interpolating
the bar toward confirmed progress. Transitions take about 120 ms per phase, capped at 600 ms;
whole missed iterations are not replayed. Successful completion lets the final transition
finish before releasing the terminal. Failures, cancellation, and wait timeouts bypass it.
When a later phase confirms federation has finished, the animation shows the full contribution
count before advancing its highlight to Aggregating; a new iteration resets the count.
This animation does not change network polling or reported contribution counts. Notebook
cards and plain output continue to update only when execution/status updates arrive.

Use ordinary Python logging for diagnostics: the `ifed` logger emits artifact paths at
INFO and requirements, dataset policies, and compilation paths at DEBUG. SDK progress
leaves stdout available for your results.

For an outer iteration bar, install and use tqdm yourself with IFED progress disabled:

```python
from tqdm.auto import trange

with ifed.session(plan, datastore, progress=False) as run:
    for _ in trange(10, desc="Iterations"):
        state = run.step().result()
```

Save results directly from your script:

```python
with ifed.submit(plan, datastore) as task:
    state = task.result()
torch.save(state.params, "model.pt")
```

`Plan` contains computation callbacks; saving and plotting use ordinary Python after
`result()`. There is no export callback or handle `export()` method.

`session.step(state=None)` starts one iteration in the background and returns a standard
`concurrent.futures.Future`. Only one iteration may run per session. Local runs execute
in sequence within one Python process; remote sessions can run independently:

```python
with ifed.session(plan, datastore) as session:
    initial = session.result()
    future = session.step()  # Defaults to the saved initial state, then the last success.
    state = future.result()
    state = session.step(state).result()
```

`future.result()` waits and raises that iteration's error if it failed. A later step can
continue from the last successful state (or the initial state if none succeeded); each
Future retains its own outcome. `session.result()` waits for the latest Future and reports
its error too, or returns the initial state before any step. Do not mutate an explicit
input state until its Future finishes.

`future.result(timeout=...)` only limits waiting. It does not cancel the iteration, and
calling `future.result()` again can retrieve its eventual outcome. For a remote step,
`future.cancel()` requests cancellation of that specific iteration and waits for its outcome.
It returns `True` only when cancellation is confirmed: `future.cancelled()` is then `True`
and `.result()` raises `concurrent.futures.CancelledError`. If completion or another failure
wins the race, `cancel()` returns `False` and the Future retains that result or error.
Cancelling an older Future never cancels a newer iteration. `session.cancel()` cancels the
whole remote task.

Local iterations cannot be interrupted: their Future's `cancel()` returns `False`, and local
`close()` waits before cleaning scratch files. Remote `close()` cancels the task by default;
`cancel_on_exit=False` leaves it running and its Future remains usable while Python is running.
A timeout that exits the `with` block still triggers this close policy. Closed sessions reject
new steps.

Pass `attach_to=task_id` to `submit()` or `session()` to reopen existing remote work:

```python
plan = build()
store = ifed.FederatedDatastore(server="prod", population="/hive", cardinality=2)
with ifed.session(plan, store, attach_to=task_id, cancel_on_exit=False) as run:
    state = run.result()
```

If remote `submit()` or `session()` fails after receiving a task ID but before returning
its handle, the original exception carries `task_id` and `server` attributes. Python 3.11+
also displays a recovery note with the attachment call. Reopen that task using the same
plan and server; the task may still be running. Errors before the SDK receives a task ID
cannot provide these recovery details.

Both creation and attachment use the supplied local plan. Attachment uses its state type to
read results; it does not download, compile, or upload a plan, or call `init()`. The remote
task continues using its already-submitted callbacks, so keep the local state definition
compatible with that task. Datastore settings other than `server`, and creation options
such as `iterations` and metrics settings, apply only when `attach_to` is omitted.

`submit()` attaches to managed tasks, and `session()` attaches to client-driven tasks;
using the wrong function reports an error. For a managed task, `result()` waits for its final
state. For a session, it follows the latest accepted iteration and returns its state, or
raises its failure/cancellation. Before any iteration has started it returns the saved initial
state. An attached session can continue with `run.step().result()`; a running iteration must
finish first. A failed iteration consumes its number, while the next step defaults to the
last successful state. Attachment does not request another iteration or rerun completed work.

`cancel_on_exit=True` is the default for both creation and attachment. Pass `False` to leave
remote work running after closing the handle. Attachment requires a driver with the attachment
endpoint and retained state artifacts. Sessions created without a saved initial state can
attach after a successful iteration; if no usable state exists, attachment reports that
instead of rerunning initialization.

See [managed-task attachment](../../../examples/pytorch-builder/README.md),
[session attachment](../../../examples/pytorch-text-session/README.md), and
[client optimizer state](../../../examples/pytorch-client-optimizer/README.md).

For a `LocalDatastore`, both accept `device="auto"` (default), `"cpu"`, `"mps"`,
or `"cuda"`; explicit unavailable devices fail before compilation. See
[local device selection](gpu.md#local-execution) for examples and remote settings.

Discarded, unscripted plans can be garbage-collected along with their network, Source or
Mapper, and any copies cached by `plan.loss()`, once no other references remain. Keeping
`plan.model` or one of its instances keeps that state available. TorchScript compilation
adds PyTorch's own global class caches, so dropping a compiled plan does not guarantee
that its Python state is released.

| Entry point | Flow | What each agent does | What travels |
|---|---|---|---|
| [`build_train`](#build_train) | `Flow.Train` | trains locally, and evaluates a holdout when `evaluate=` is set | parameters both ways, plus metrics |
| [`build_evaluate`](#build_evaluate) | `Flow.Evaluate` | scores every row it holds; trains nothing | metrics only |
| [`build_collect`](#build_collect) | `Flow.Collect` | maps its rows to one NamedTuple | that NamedTuple, one per agent |

In the signatures below `Rows` is `Dict[str, torch.Tensor]`, one tensor per column, and `Scores` is `Dict[str, float | List[float]]`, a number per name or bin counts for a histogram. `SourceFn`, `LossFn` and `EvaluateFn` are plain functions of the shapes each bullet gives — none of them takes `self`.

For a custom Source, each network argument reads the output tensor of the same name. Source owns reshaping, stacking, and dtype conversion. For example,
`forward(x)` reads `source_output["x"]`; `nn.Linear.forward(input)` reads `source_output["input"]`.
For multiple arguments, `forward(input_ids, mask)` reads those keys regardless of dictionary
order. Names come from the Python signature or TorchScript schema. Every declared argument
must have a matching key; extra tensors remain available to loss and evaluation callbacks.
A Dataset class as Source concatenates every numeric field except the target into one float
matrix, in declaration order. Vector and matrix fields flatten per row in row-major order.
String fields are rejected by name, and the network must accept exactly one tensor argument.

For tabular data, no Source function is needed:

```python
class Samples(ifed.Dataset):
  input = ifed.Float(4)
  target = ifed.Float()

plan = ifed.build_train(
  net=torch.nn.Linear(4, 1), source=Samples, loss=ifed.Loss.mse,
)
```

`nn.Linear.forward(input)` receives the concatenated matrix, and loss reads `target`. The target defaults
to `"target"` for every Source form; field order never selects it. Use `target="label"` for a
different name. Changing field declaration order changes the input layout. The network argument name does
not affect the Dataset shortcut.

To migrate a custom Source that relied on `features=` or automatic concatenation, construct
the matrix in Source and return it under the network's argument name:

```python
def source(data: Iris) -> ifed.Rows:
  return {
    "x": torch.stack([
      data.sepal_length.tensor(), data.sepal_width.tensor(),
      data.petal_length.tensor(), data.petal_width.tensor(),
    ], dim=1),
    "species": data.species.tensor(),
  }
```

`features=` is removed, and there is no binding-mode option.

### `build_train`

**`build_train(*, net: nn.Module, source: type[Dataset] | SourceFn | Source, loss: LossFn, target: str = "target", batch_size: int | None = 32, shuffle: bool = True, evaluate: Evaluate | EvaluateFn | None = None, metrics: Metrics | None = None, strategy: Strategy | None = None, input_dir: str | None = None) -> Plan`** — assemble a training plan around a plain `nn.Module`. Every keyword and the named-input contract: [builder example](../../../examples/pytorch-builder/README.md).

```python
plan = ifed.build_train(net=IrisNet(), source=source, target="species",
                        loss=ifed.Loss.cross_entropy)
```

`strategy=None` creates a fresh `FedAvg()` for each build.

The round reports two numbers of its own under no stage prefix, read with `bundle.overall(...)`: `loss`, the row-weighted mean of every `loss()` call, and `n`, the rows the agent holds. `n` is the first dataset's row count, taken before `source()` returns — so a filtering `source()` reports the pre-filter count, a holdout is counted in, and with several datasets it is the first one's length. `FedAvg` weights the average by it.

### `build_evaluate`

**`build_evaluate(*, net: nn.Module, source: type[Dataset] | SourceFn | Source, evaluate: EvaluateFn, target: str = "target", batch_size: int | None = 1024, metrics: Metrics | None = None, strategy: Strategy | None = None, input_dir: str | None = None) -> Plan`** — assemble a measuring plan: every agent scores `net` on its own rows, nothing trains.

The weights measured are the ones `net=` carries into the compiled `model.pt`, so load a checkpoint into it before the build to score that checkpoint. The net's parameters are neither sent nor aggregated, so every agent scores exactly those weights, and no holdout is drawn — every row `source()` returns is scored. Nothing carries forward, so `ifed.submit` defaults this plan to **one** iteration: a second round would measure the same weights and its pool would replace the first round's. It is the same round a hand-written `Flow.Evaluate` plan expresses, assembled for you.

- `net` — the `nn.Module` to measure, and the plan's name. Each forward parameter receives the Source output tensor of the same name, unchanged.
- `source` — a `Dataset` class, a `source(data: MyDataset) -> Rows` function, or an [`ifed.Source`](#with-build_train) instance whose `forward` is that function.
- `evaluate` — `evaluate(output, target) -> Scores`, plus a `data: Rows` parameter by name for the rest of `source()`'s columns. Required, since it is the only thing the round produces, and a bare function: `Evaluate(fn, holdout=..., at=...)` is refused, because `holdout=` and `at=` belong to training. It must return the same names for every agent, every round: the round keeps the largest group of agents whose names match exactly and skips the rest, so a name emitted only when the data asks for it — `if hot > 0: scores["rare"] = ...` — drops whichever agents did not hit that branch. Record every name unconditionally.
- `target` — the Source output tensor `evaluate` reads; it cannot also be a network input. Defaults to `"target"` for every source.
- `batch_size` — rows per forward pass, or `None` for the whole dataset in one batch, which copies it: the agent holds the rows twice at peak. A throughput knob here, not a training knob: nothing steps an optimizer, so the batch only decides how many rows one pass carries, which is why the default is 1024 where `build_train`'s is 32. It is a trade, not a free win: the pass takes no gradient, but 1024 rows still hold ~32x the activations of 32 on agent hardware you do not pick, so lower it for a net whose layers are wide.
- `metrics` — the accumulator `evaluate` measures into. Every name `evaluate` returns is registered on it first, and that registration is what says how the score pools across agents. The default `Metrics()` registers nothing, so it is refused: pass `Metrics().register(avg=["acc"])`, or a `BinaryMetrics`/`MulticlassMetrics(n)`/`RegressionMetrics` whose own `update()` names its keys.
- `strategy` — the object owning the four server phases. `None` creates a fresh [`MetricAgg()`](#metricagg), which pools the metrics and carries no parameters. A strategy that averages parameters — `FedAvg`, `FedSgd` — is not just a poor default: this round sends none, so it finds every agent unusable and the round fails on the server in round one.
- `input_dir` — the directory the build reads from. Must exist. Defaults to the caller's directory.

```python
def accuracy(output: Output, target: Target) -> Scores:
  return {"acc": float((output.argmax(dim=1) == target.long()).float().mean())}


plan = ifed.build_evaluate(net=IrisNet(), source=source, target="species", evaluate=accuracy,
                           metrics=ifed.Metrics().register(avg=["acc"]))
```

Three things to know when moving over from `build_train(evaluate=...)`:

- **The metric name carries no stage prefix.** No stage schedules this round, so a score named `acc` lands under `acc`, where `build_train(evaluate=...)` reports `after_train_acc`. Read it with `bundle.overall("acc")`.
- **`n` comes from the accumulator.** `BinaryMetrics`, `MulticlassMetrics` and `RegressionMetrics` each report `n` for the rows they scored; a plain `Metrics()` reports no `n` at all.
- **There is no `loss` at all.** The flow takes no gradient, so there is no `loss=` to pass and no `loss` scalar reported. `plan.loss` is not available either — build the same net through `build_train` to score a loss.

### `build_collect`

**`build_collect(*, map: Callable | Mapper, reduce: Callable | Reducer, input_dir: str | None = None) -> Plan`** — assemble a map-reduce plan: every agent measures its own rows, the server reduces. No net, no loss, no `forward`, no metrics.

- `map` — `map(raw: MyDataset) -> MyStats`, or an [`ifed.Mapper`](#mapper) instance whose `forward` is that function. It is scripted and runs once per round over the agent's whole dataset, reading the dataset through the view its annotation names. What it returns is what the agent sends, so return aggregates: sized O(columns), not O(rows), because the server holds every agent's stats at once — `reduce` is handed the whole list, so a `Reducer` cannot stream them.
- `reduce` — `reduce(states: List[MyStats]) -> MyServerState`, or an [`ifed.Reducer`](#reducer) instance whose `reduce` is that method. Plain Python on the server, never scripted. What it returns is the **final** server state, the one `task.result()` hands back: there is no finalize to write after it, so saving the result is the caller's own business. It is also the whole server side, and the trust boundary with it: none of the guards `FedAvg` and `MetricAgg` apply run here — no non-finite value skipped, no majority key filter, no outlier weight cap, no `max_skipped` budget — and its return is the result, so there is no next round to recover in. One agent sending `inf` reaches `task.result()` unless `reduce` checks. Each round stands alone — `reduce` sees only the agents of its own round and its return replaces the state rather than adding to it — so `ifed.submit` defaults this plan to **one** iteration.
- `input_dir` — the directory the build reads from, so a relative path in the `Mapper`'s `__init__` or in `Reducer.init` resolves against it. Must exist. Defaults to the caller's directory.

```python
class Counts(NamedTuple):
  rows: int
  sums: Dict[str, torch.Tensor]


def count(raw: Iris) -> Counts:
  width = raw.get_float("sepal_width").tensor()
  return Counts(rows=raw.len(), sums={"sepal_width": width.sum()})


def total(states: List[Counts]) -> Counts:
  sums: Dict[str, torch.Tensor] = {}
  for state in states:
    for name, value in state.sums.items():
      sums[name] = sums[name] + value if name in sums else value
  return Counts(rows=sum(s.rows for s in states), sums=sums)


plan = ifed.build_collect(map=count, reduce=total)
```

`reduce` sees only the agents of the round it runs in, and the state it returns replaces the previous one, so a second iteration re-collects rather than accumulates.

#### The empty state each class starts from

Two NamedTuples carry a collect round: the one `map` returns and the one `reduce` returns. The empty instance a round starts from is derived field by field from the annotations.

| Field annotation | Empty value |
|---|---|
| `Dict[...]` | `{}` |
| `List[...]` | `[]` |
| `Optional[X]` | `None` |
| `int` / `float` / `bool` / `str` | `0` / `0.0` / `False` / `""` |
| a nested NamedTuple | derived the same way, field by field |
| `torch.Tensor` | `torch.zeros(0)` on the `map` class; refused on the `reduce` class |

Nothing reads the empty `map` class — a collect round's `load` does nothing — so an empty tensor there needs no shape. The empty `reduce` class is the state the task uploads for round one, so a `torch.Tensor` field is refused at build time, naming the field: declare it `Optional[...]`, or name the uploaded value yourself with `init` on an [`ifed.Reducer`](#reducer). `reduce` is never handed it — each round's return replaces the state — so it is not an accumulator to add into.

### `Mapper`

Base class for a `map` that carries state. Subclass it and write `forward(self, raw: MyDataset) -> MyStats`, returning the NamedTuple the agent sends.

Whatever `__init__` puts on `self` — a column list read off `MyDataset.schema`, a vocabulary, a threshold — is scripted into `model.pt` and travels to every agent. Reach for it over a free function whenever the map needs state: a free function cannot iterate a list constant under TorchScript, while a `List[str]` set on `self` iterates fine. Its parameters never travel, so a `requires_grad` one is refused.

The map reads CPU dataset views, including on GPU agents. Store tensor state as ordinary CPU
attributes, such as `self.scale = torch.tensor([[2.0]], device="cpu")`. These are serialized in
`model.pt` and stay on CPU when the model moves to a GPU. Registered buffers and parameters move
with the model and can cause a device mismatch with the views. The same convention applies to
[`Source`](#cpu-tensor-state).

```python
class ColumnSums(ifed.Mapper):
  names: List[str]     # a class annotation, so TorchScript types the attribute

  def __init__(self):
    super().__init__()
    self.names = [f.name for f in Iris.schema if "float" in f.dtype]

  def forward(self, raw: Iris) -> Counts:
    sums: Dict[str, torch.Tensor] = {}
    for name in self.names:
      sums[name] = raw.get_float(name).tensor().sum()
    return Counts(rows=raw.len(), sums=sums)


plan = ifed.build_collect(map=ColumnSums(), reduce=total)
```

### `Reducer`

Base class for a `reduce` that carries state, and the way to name the state the task uploads for round one. Subclass it and write `reduce(self, states: List[MyStats]) -> MyServerState`. It runs on the server as plain Python, never scripted, so it may hold and use anything.

**`init(self) -> MyServerState`** — optional; the state the task uploads for round one. Write it when that state cannot be derived from the annotations, which is what a `torch.Tensor` field on the server-state class means. `reduce` is never handed it, so it is not an accumulator to add into.

```python
class Sums(NamedTuple):
  rows: int
  total: torch.Tensor


def add(raw: Iris) -> Sums:
  return Sums(rows=raw.len(), total=raw.get_float("sepal_width").tensor().sum())


class Totals(ifed.Reducer):
  def init(self) -> Sums:
    return Sums(rows=0, total=torch.tensor(0.0))

  def reduce(self, states: List[Sums]) -> Sums:
    return Sums(rows=sum(s.rows for s in states),
                total=torch.stack([s.total for s in states]).sum())


plan = ifed.build_collect(map=add, reduce=Totals())
```

### `MetricAgg`

**`MetricAgg(*, max_skipped: float = 0.5)`** — the four server phases of a round that trains nothing: pool the agents' metrics and leave the model alone. The default `strategy=` for [`build_evaluate`](#build_evaluate).

- `max_skipped` — how much of a round may be skipped before the round fails, as a share of the agents in it. `0.0` fails on the first unusable agent; `1.0` pools whatever is left.

No parameters travel in any of the four phases. `prepare` sends none, so every agent measures the weights the plan baked into `model.pt`, and `finalize` carries none forward — the model a round starts from is the model it ends with. `build_evaluate` reads only the strategy's four server callbacks; training settings such as `optimizer`, `local_epochs` and `seed` are ignored. Load the weights to measure into `net=` before building the plan.

An agent whose metrics the round cannot pool is skipped with a `RuntimeWarning` instead of failing the round — an avg weight, or a row count `n` where the round reports one, that is negative or not finite, or a set of metric keys the majority of the round disagrees with. An agent that reports no rows is pooled, not skipped: an empty shard is a measurement, and nothing here weights by the count. Past `max_skipped` of the round, and on a round where nothing is poolable, it fails instead.

`FedAvg`, `FedSgd`, and `MetricAgg` reject invalid row counts and average weights, and
non-finite scalar values or histogram counts. They also check declared scalar reductions
and histogram boundaries against the plan's metric schema. For example, a metric registered
with `avg=["accuracy"]` must arrive as `accuracy_avg`, not `accuracy_sum`. A scalar cannot
replace a declared histogram, or vice versa. Stage prefixes are handled separately from the
metric name. Declarations do not require every metric to appear in each contribution;
consistency of the reported key sets is still checked across contributions.

Histogram boundaries must be finite, strictly increasing, and have one more entry than the
bin counts. Missing or different declared boundaries reject the contribution. Histograms
registered without an axis must arrive without boundaries. Names not declared by the
accumulator remain subject to the existing value and majority-schema checks.

An invalid metric skips the entire agent contribution, including its model update. Metric
and parameter rejections share one `max_skipped` budget measured against the original
contribution count. Both reductions use the same surviving agents, without filtering again.

The builder creates one `AgentSchema`, available as `plan.agent_schema`. The server uses
its state type to validate incoming data, and passes the same schema to strategy callbacks
with the required signature `aggregate(states, *, agent_schema)`. Built-in strategies use it
to select valid contributions. Custom overrides must accept the keyword and forward it to
`super().aggregate()` when using built-in validation. The builder rejects strategies that
do not accept it. A bound `plan.aggregate(states)` supplies the schema automatically.
Strategies store no schema and receive no `Metrics` accumulator.

```python
strategy = ifed.MetricAgg(max_skipped=0.0)   # one unusable agent fails the round
```

### `AgentSchema`

**`AgentSchema(state_type, params=None, metrics={})`** — the declared
structure and constraints of an agent's output state.

- `state_type`: the `dump()` return type, which must agree with the element type of the
  aggregate callback's input. The `load()` input describes the opposite direction and may differ.
- `params`: parameter names mapped to `(shape, dtype)`, for example
  `{"weight": ((2, 3), torch.float32)}`. `None` means unknown constraints; `{}` expects no
  parameters. The training builder includes only trainable `net` parameters, for both weights
  and gradients. Evaluation expects no parameters. Frozen parameters and buffers are excluded.
- `metrics`: unprefixed scalar reductions and histogram boundaries from `metrics.metric_schema()`.
  Training and evaluation share this registration: the training builder requires `n` to be a
  sum and `loss` to be a weighted average. A conflicting declaration fails when building the
  plan. To report a sum of evaluation losses, use a distinct name such as `total_loss`.

`dump()` uses the same accumulator's `track()` and `collect()` methods. One metric name has
one reduction across all stages; no separate training accumulator or schema is needed.

Parameter names, shapes, and dtypes are checked against the plan even when most agents report
something different. A mismatch skips the whole contribution within the same `max_skipped`
budget as metric failures. Structural type errors still fail when decoding incoming state.

Handwritten plans infer only the output-state type from annotations. Supply richer constraints
explicitly with `Plan(..., agent_schema=schema)` or `Compiler(...).compile(..., agent_schema=schema)`;
the SDK does not execute `dump()` or infer metric meanings from arbitrary model code.
Direct strategy calls must pass a schema:

```python
schema = ifed.AgentSchema(
    state_type=ifed.AgentState,
    params={"weight": ((2, 3), torch.float32)},
    metrics=metrics.metric_schema(),
)
result = strategy.aggregate(agent_states, agent_schema=schema)
```

Without declared constraints, the existing majority rules apply, including histogram
boundaries; an ambiguous histogram tie fails. Histograms with no boundaries on any
contribution remain supported.

---

## Configuration

See [federate config](federate-config.md).

Builders and handwritten models validate configuration during construction and again
before serialization. `local_epochs` and `batch_size` require positive integers
(`batch_size=None` selects one full batch); booleans, strings and fractional counts
are rejected. `shuffle` requires a boolean, and evaluation stages require a nonzero
bitmask of `EvalStage` values.

### `Flow`

What the agent does each round. Passed as `super().__init__(flow=...)`.

**`Flow.Train(optimizer: Optimizer | None = None, local_epochs: int = 1, shuffle: bool = True, evaluate: TrainEvaluate | None = None)`** — train locally.

- `optimizer` — an `Optimizer.*` instance, or `None` for FedSGD (upload raw gradients).
- `local_epochs` — passes over local data per round (must be `1` for FedSGD).
- `shuffle` — permute train indices each epoch.
- `evaluate` — a `TrainEvaluate`, or `None` to disable evaluation.

```python
Flow.Train(optimizer=Optimizer.Adam(lr=1e-3), local_epochs=3,
           evaluate=TrainEvaluate(stage=EvalStage.AFTER_TRAIN, dataset_frac=0.2))
```

**`Flow.Evaluate()`** — run `source()` then `evaluate()` only, no training. Requires an `evaluate()` method.

```python
super().__init__(flow=Flow.Evaluate())
```

**`Flow.Collect()`** — run `source()` and `dump()` only (no `forward`/`loss`/`evaluate`). For collecting statistics like per-agent medians or vocabularies.

```python
super().__init__(flow=Flow.Collect())
```

### `Optimizer`

Local optimizers. Optimizer state (momentum, Adam moments) resets every round.

All optimizer values must be finite numbers, excluding booleans. Learning rate,
momentum and weight decay must be nonnegative; Adam/AdamW betas must be in `[0, 1)`.

**`Optimizer.Sgd(lr: float = 0.01, momentum: float = 0.0, weight_decay: float = 0.0)`**

- `lr` — learning rate.
- `momentum` — SGD momentum factor.
- `weight_decay` — L2 penalty coefficient.

```python
Optimizer.Sgd(lr=0.01, momentum=0.9)
```

**`Optimizer.Adam(lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.0)`**

- `lr` — learning rate.
- `beta1` — first-moment (mean) decay rate.
- `beta2` — second-moment (variance) decay rate.
- `weight_decay` — L2 penalty coefficient.

```python
Optimizer.Adam(lr=1e-3)
```

**`Optimizer.AdamW(lr: float = 0.001, beta1: float = 0.9, beta2: float = 0.999, weight_decay: float = 0.01)`** — Adam with decoupled weight decay.

- `lr` — learning rate.
- `beta1` — first-moment (mean) decay rate.
- `beta2` — second-moment (variance) decay rate.
- `weight_decay` — decoupled weight-decay coefficient.

```python
Optimizer.AdamW(lr=1e-3, weight_decay=0.01)
```

### `TrainEvaluate`

**`TrainEvaluate(stage: EvalStage, dataset_frac: float)`** — turns on in-training evaluation: holds out `dataset_frac` of records and runs `evaluate()` at the chosen `stage`(s). Both fields required.

- `stage` — `EvalStage` flag(s) for when `evaluate()` runs; combine with `|`.
- `dataset_frac` — fraction of local records (0–1) held out for evaluation.

```python
TrainEvaluate(stage=EvalStage.BEFORE_TRAIN | EvalStage.AFTER_TRAIN, dataset_frac=0.2)
```

### `EvalStage`

Bitmask of when `evaluate()` runs. Combine with `|`.

| Flag | Value | When |
|---|---|---|
| `EvalStage.NONE` | 0 | No stage prefix (for metrics tracked outside `evaluate()`). |
| `EvalStage.BEFORE_TRAIN` | 1 | Before the first epoch. |
| `EvalStage.AFTER_EPOCH` | 2 | After every epoch. |
| `EvalStage.AFTER_TRAIN` | 4 | After the last epoch. |

```python
stage = EvalStage.AFTER_EPOCH | EvalStage.AFTER_TRAIN
```

### `EvalContext`

**`EvalContext(stage: EvalStage, epoch: int = -1)`** — NamedTuple passed to metric accumulators so they can prefix keys by stage/epoch. `evaluate()` receives one directly as its `ctx` parameter.

- `stage` — the `EvalStage` for the keys being tracked.
- `epoch` — epoch index, or `-1` when not epoch-scoped.

```python
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

---

## Datasets

See [datasets](datasets.md).

### `Dataset`

Base class for a dataset schema. Declare fields as class attributes with [field descriptors](#field-descriptors).

```python
class Iris(Dataset):
  sepal_length = Float()
  species = Integer()
```

**`Dataset.schema`** — list of [field-descriptor objects](#descriptor-objects), one per declared column. Read it (usually in `__init__`) to drive code from tags/dtypes instead of hard-coding column names.

```python
feature_names = [f.name for f in Telemetry.schema if "feature" in f.tags]
```

#### Naming the data a script runs on

Four constructors on every `Dataset` subclass build the entries a datastore takes, so the dataset
is named by its class instead of a string that has to match one. Rows are checked against the
declared fields as they are handed over.

| Constructor | Returns | Use |
|---|---|---|
| `Iris.from_parquet(path, transform=None)` | `ParquetDataset` | one local agent's parquet file; `transform` rewrites the loaded `pyarrow.Table` |
| `Iris.from_rows([{field: value}, ...])` | `BuiltInDataset` | rows written in the script, no file on disk |
| `Iris.from_columns(field=[...], ...)` | `BuiltInDataset` | the same rows a column at a time; every column carries one value per record |
| `Iris.from_federation(min_count=1, slice=None, version=None, name=None)` | `FederatedDataset` | what a real agent must hold; `name` is the registered dataset name when it differs from the class, which then becomes its alias |

For `from_rows` and `from_columns`, numeric lists may be nested: integer values become int64,
boolean values become bool, and floating values become float32. Mixed integer and floating
lists become float32. Tensor values retain their explicit dtype; use them for other widths.

```python
store = ifed.LocalDatastore(datasets=[Iris.from_parquet("iris.parquet")] * 2)
store = ifed.LocalDatastore(datasets=[Iris.from_rows(rows), Iris.from_rows(rows)])
store = ifed.FederatedDatastore(server="stgn", population="/hive", cardinality=2,
                                datasets=[Iris.from_federation(min_count=100)])
```

One entry per agent: a `LocalDatastore` has no cardinality, so two entries of a dataset are two
agents. `submit()` and `session()` compare the datastore against the datasets a `build_train`
plan reads and fail before compiling anything.

> In the signatures below, `self` is the `Dataset` instance — i.e. the `raw` parameter your `source(self, raw: Iris)` receives. Examples call them on `raw`.

**`len(self) -> int`** — number of rows.

```python
n = raw.len()
```

**`values(self) -> Dict[str, torch.Tensor]`** — all non-string fields as a dict, keyed by column name (quick `source()` passthrough).

```python
def source(self, raw: Iris) -> Dict[str, torch.Tensor]:
  return raw.tensors()
```

**`filter(self, mask: torch.Tensor) -> Dataset`** — keep only the rows where `mask` is true; every column stays aligned to the surviving rows.

- `mask` — a 1-D boolean tensor of shape `[N]`, one entry per row in row order, with the same `N` as `raw.len()`.

Build the mask from column comparisons and combine with boolean operators:

- from a value: `col.tensor() > 0`
- from null state: `~col.is_null()`
- from a string: `str_col.eq("x")`, `str_col.contains("err")`
- combine: `&` (and), `|` (or), `~` (not)

```python
score = raw.get_float("score").tensor()                  # [N] float tensor
mask = (score > 0) & ~raw.get_float("score").is_null()  # [N] bool tensor
valid = raw.filter(mask)                                # rows where mask is True
```

**`select(self, columns: List[str]) -> Dataset`** — keep only the named columns.

- `columns` — the column names to retain.

```python
subset = raw.select(["score", "age", "target"])
```

**`join(self, other: Dataset, on: str, how: str) -> Dataset`** — join on a shared key column.

- `other` — the `Dataset` to join with.
- `on` — the shared key column name (present in both datasets).
- `how` — join type: `"inner"` / `"left"` / `"right"` / `"outer"`.

```python
merged = events.join(labels, "request_id", "inner")
```

**`join_on(self, other: Dataset, left_on: str, right_on: str, how: str) -> Dataset`** — join on differently-named keys.

- `other` — the `Dataset` to join with.
- `left_on` — key column in this dataset.
- `right_on` — key column in `other`.
- `how` — join type: `"inner"` / `"left"` / `"right"` / `"outer"`.

```python
merged = events.join_on(labels, "request_id", "id", "left")
```

Single-column getters — each takes one argument, `name` (`str`), the column name:

| Method | Returns |
|---|---|
| `get_float(self, name: str)` | [`FloatColumn`](#floatcolumn) |
| `get_integer(self, name: str)` | [`IntegerColumn`](#integercolumn) |
| `get_boolean(self, name: str)` | [`BooleanColumn`](#booleancolumn) |
| `get_categorical(self, name: str)` | [`CategoricalColumn`](#categoricalcolumn) |
| `get_string(self, name: str)` | [`StringColumn`](#stringcolumn) |

```python
median = raw.get_float("score").percentile(50.0)
```

All-columns-of-a-type getters — none take arguments:

| Method | Returns |
|---|---|
| `floats(self)` | [`FloatColumns`](#plural-column-types) |
| `integers(self)` | `IntegerColumns` |
| `booleans(self)` | `BooleanColumns` |
| `categoricals(self)` | `CategoricalColumns` |
| `strings(self)` | [`StringColumns`](#stringcolumns) |

```python
features = raw.floats().tensors()   # [N, K]
```

**`show(self) -> None`** — print the dataset as a pandas-style table (debugging).

---

## Field descriptors

Declare columns inside a `Dataset`. All accept `tags` (user labels for grouping via `schema`). `Float`, `Boolean`, `Integer`, and `Categorical` take a per-record `*shape` (vectors/matrices); `String` is scalar-only (variable-length).

**`Float(*shape: int, bits: int = 32, tags: List[str] | None = None)`** — float column.

- `*shape` — per-record dimensions for vector/matrix columns; omit for a scalar.
- `bits` — float width (`16` / `32` / `64`).
- `tags` — user labels for grouping via `schema`.

```python
score = Float()
embedding = Float(128)            # [N, 128]
speed = Float(tags=["feature"])
```

**`Integer(*shape: int, bits: int = 64, tags: List[str] | None = None)`** — integer column.

- `*shape` — per-record dimensions for vector/matrix columns; omit for a scalar.
- `bits` — integer width (`8` / `16` / `32` / `64`).
- `tags` — user labels for grouping via `schema`.

```python
age = Integer()
token_ids = Integer(64)           # [N, 64]
request_id = Integer(tags=["key"])
```

**`Boolean(*shape: int, tags: List[str] | None = None)`** — boolean column.

- `*shape` — per-record dimensions; omit for a scalar.
- `tags` — user labels for grouping via `schema`.

```python
clicked = Boolean(tags=["target"])
```

**`String(tags: List[str] | None = None)`** — variable-length string column.

- `tags` — user labels for grouping via `schema`.

```python
language = String(tags=["categorical"])
```

**`Categorical(*shape: int, tags: List[str] | None = None)`** — integer category index for embedding lookup (int64).

- `*shape` — per-record dimensions for sequences of category indices; omit for a scalar.
- `tags` — user labels for grouping via `schema`.

```python
group = Categorical()
token_seq = Categorical(32)       # [N, 32]
```

### Descriptor objects

Each entry in `Dataset.schema` is the descriptor object you created above, with its name filled in. These are the attributes you read when introspecting a schema:

| Attribute | Type | Meaning |
|---|---|---|
| `.name` | `str` | Column name (the attribute name in the `Dataset`; set automatically). |
| `.dtype` | `str` | Storage dtype: `"float32"` / `"float16"` / `"float64"`, `"int8"`…`"int64"`, `"bool"`, `"string"`, `"categorical"`. |
| `.shape` | `tuple` | Per-record dimensions — `()` for a scalar, `(128,)` for `Float(128)`, `(3, 32, 32)` for `Float(3, 32, 32)`. |
| `.bits` | `int \| None` | Numeric bit width (e.g. `32`); `None` for `String`/`Boolean`. |
| `.tags` | `List[str]` | The labels you passed via `tags=`. |

```python
class Telemetry(Dataset):
  speed = Float(tags=["feature"])
  language = String(tags=["categorical"])

# Introspect in __init__:
features = [f.name for f in Telemetry.schema if "feature" in f.tags]   # ["speed"]
strings  = [f.name for f in Telemetry.schema if f.dtype == "string"]   # ["language"]
```

---

## Columns

Column objects are what you manipulate inside `source()`. Singular types wrap one column (1-D); plural types wrap several stacked as `[N, K]`. In every signature below, `self` is the column object you got from a getter like `raw.get_float("score")` or `raw.floats()`.

### Common single-column methods

`FloatColumn`, `IntegerColumn`, `BooleanColumn`, and `CategoricalColumn` each expose the four methods below with identical behavior. `value` differs by type and is documented per type. (`StringColumn` is different — see its section.)

**`len(self) -> int`** — number of rows.

```python
n = raw.get_float("score").len()
```

**`is_null(self) -> Tensor`** — bool mask, true where the value is null/missing.

```python
valid = raw.filter(~raw.get_float("score").is_null())
```

**`name(self) -> str`** — the column's name.

```python
label = raw.get_float("score").name()   # "score"
```

**`show(self) -> None`** — print the column to stdout (debugging).

```python
raw.get_float("score").show()
```

### `FloatColumn`

**`value(self) -> Tensor`** — the values as a 1-D float tensor.

```python
x = raw.get_float("score").tensor()   # [N]
```

**`percentile(self, q: float) -> float`** — q-th percentile, ignoring NaN/Inf/null.

- `q` — the percentile to compute, in `0`–`100` (e.g. `50.0` for the median).

```python
median = raw.get_float("score").percentile(50.0)
```

**`iqr(self) -> float`** — interquartile range (Q75 − Q25), ignoring NaN/Inf/null.

```python
spread = raw.get_float("score").iqr()
```

**`min(self) -> float`** — minimum value, ignoring NaN/Inf/null.

```python
lo = raw.get_float("score").min()
```

**`max(self) -> float`** — maximum value, ignoring NaN/Inf/null.

```python
hi = raw.get_float("score").max()
```

**`robust_scale(self, median: float, factor: float, clip_radius: float) -> FloatColumn`** — robust-scale + smooth-clip; NaN/Inf/null → 0. `scaled = factor*(x-median)`, `result = scaled / sqrt(1 + (scaled/clip_radius)^2)`.

- `median` — center to subtract (typically `col.percentile(50.0)`).
- `factor` — scale multiplier (typically `1.0 / col.iqr()`).
- `clip_radius` — smooth-clip radius in scaled units.

```python
col = raw.get_float("score")
scaled = col.robust_scale(col.percentile(50.0), 1.0 / col.iqr(), 3.0)
```

### `IntegerColumn`

**`value(self) -> Tensor`** — the values as a 1-D int64 tensor.

```python
ages = raw.get_integer("age").tensor()
```

**`to_float(self) -> FloatColumn`** — cast to a `FloatColumn` (enables `percentile`/`iqr`/`robust_scale`).

```python
raw.get_integer("age").to_float().robust_scale(m, f, 3.0)
```

### `BooleanColumn`

**`value(self) -> Tensor`** — the values as a 1-D bool tensor.

```python
active = raw.get_boolean("active").tensor()
```

**`to_signed(self) -> IntegerColumn`** — map True→1, False→−1, Null→0.

```python
feat = raw.get_boolean("active").to_signed().tensor().float()
```

### `CategoricalColumn`

**`value(self) -> Tensor`** — the indices as a 1-D int64 tensor; `0`=UNK, `1`=NULL, `2+`=known categories.

```python
idx = raw.get_categorical("group").tensor()
```

### `StringColumn`

String columns are not tensors and can't go into the training dict directly. Use them inside `source()` to derive tensors — encode with `to_categorical`, hash with `hash`, or build boolean masks with `eq`/`contains`/`starts_with`/`match` — and return those.

**`len(self) -> int`** — number of rows.

```python
n = raw.get_string("lang").len()
```

**`get(self, i: int) -> str`** — the string at row `i`.

- `i` — the row index.

```python
first = raw.get_string("lang").get(0)
```

**`eq(self, value: str) -> Tensor`** — bool mask, true where the string equals `value`.

- `value` — the string to compare each row against.

```python
mask = raw.get_string("lang").eq("Python")
```

**`contains(self, substring: str) -> Tensor`** — bool mask, true where the string contains `substring`.

- `substring` — the substring to search for.

```python
errs = raw.get_string("msg").contains("error")
```

**`starts_with(self, prefix: str) -> Tensor`** — bool mask, true where the string starts with `prefix`.

- `prefix` — the prefix to test.

```python
api = raw.get_string("path").starts_with("/api/")
```

**`match(self, pattern: str) -> Tensor`** — bool mask, true where the string matches the regex `pattern`.

- `pattern` — the regular expression to match.

```python
corp = raw.get_string("email").match(r"@company\.com$")
```

**`unique(self, min_count: int = 1) -> List[str]`** — distinct non-empty values, returned **sorted lexicographically ascending** (sorted internally — you don't sort the result yourself). Build vocabularies with this; the lexicographic order makes the vocabulary deterministic across agents.

- `min_count` — drop values occurring fewer than this many times.
- **Returns** — the deterministic vocabulary list; pass it straight to `to_categorical`.

```python
vocab = raw.get_string("lang").unique(10)
```

**`hash(self) -> IntegerColumn`** — FNV-1a int64 hash; use for join keys.

```python
key = raw.get_string("request_id").hash()
```

**`to_categorical(self, vocab: List[str]) -> CategoricalColumn`** — encode to indices (`0`=UNK, `1`=NULL, `2+`=vocab).

- `vocab` — the ordered list of known category strings.

```python
cat = raw.get_string("lang").to_categorical(["Python", "Java", "Go"])
```

**`tokenize(self, tok: Tokenizer, add_special_tokens: bool = True) -> Tuple[Tensor, Tensor]`** — tokenize each string with an [`ifed.Tokenizer`](#tokenizer). See [Tokenizer](#tokenizer) for the full contract.

- `tok` — an `ifed.Tokenizer` (loaded in `__init__`).
- `add_special_tokens` — `True` (default) applies the tokenizer.json post-processor (e.g. adds `[CLS]`/`[SEP]`); `False` omits them.
- **Returns** — `(input_ids, attention_mask)`, both `[N, max_len]` int64. `input_ids` is pad-filled with `tok.pad_id()`; `attention_mask` is `1` for real tokens, `0` for padding. Sequences longer than `max_len` are right-truncated.

```python
input_ids, attention_mask = raw.get_string("text").tokenize(self.tok)
```

**`filter(self, mask: torch.Tensor) -> StringColumn`** — keep the rows where `mask` is true.

- `mask` — a 1-D boolean tensor selecting the rows to keep.

```python
errs = raw.get_string("msg")
errs = errs.filter(errs.contains("error"))
```

**`show(self) -> None`** — print the column to stdout (debugging).

```python
raw.get_string("lang").show()
```

### Plural column types

`FloatColumns`, `IntegerColumns`, `BooleanColumns`, `CategoricalColumns` — multiple same-type columns stacked as `[N, K]`. Shared methods (`self` is the plural column object):

**`values(self) -> Tensor`** — `[N, K]` stacked tensor (the common way to build a feature matrix).

```python
features = raw.floats().tensors()   # [N, K]
```

**`names(self) -> List[str]`** — the column names (alphabetical).

```python
cols = raw.floats().names()
```

**`len(self) -> int`** — number of rows.

```python
n = raw.floats().len()
```

**`is_null(self) -> Tensor`** — `[N, K]` bool mask, true where each value is null/missing.

```python
missing = raw.floats().is_null()
```

**`show(self) -> None`** — print the columns to stdout (debugging).

```python
raw.floats().show()
```

**`get(self, name: str) -> <single column>`** — extract one column by name.

- `name` — the column name to extract.

```python
score = raw.floats().get("score")
```

**`select(self, names: List[str]) -> <same plural type>`** — subset to the named columns, **in the given order**.

- `names` — the column names to keep, in the desired output order.

```python
raw.floats().select(["latency", "speed"]).tensors()   # [N, 2]
```

**`filter(self, mask: torch.Tensor) -> <same plural type>`** — keep rows where `mask` is true.

- `mask` — a 1-D boolean tensor selecting the rows to keep.

```python
raw.floats().filter(~raw.get_boolean("target").is_null())
```

Type-specific:

**`concat(self, other: FloatColumns) -> FloatColumns`** (`FloatColumns` only) — append another `FloatColumns`.

- `other` — another `FloatColumns` with the same row count.

```python
allf = raw.floats().concat(raw.integers().to_floats())
```

**`to_floats(self) -> FloatColumns`** (`IntegerColumns` only) — cast every column to float.

**`to_signed(self) -> IntegerColumns`** (`BooleanColumns` only) — map True→1, False→−1, Null→0.

```python
bv = raw.booleans().to_signed().tensors().float()
```

### `StringColumns`

**`names(self) -> List[str]`** — the column names (alphabetical).

```python
cols = raw.strings().names()
```

**`get(self, name: str) -> StringColumn`** — extract one `StringColumn` by name.

- `name` — the column name to extract.

```python
lang = raw.strings().get("lang")
```

**`select(self, names: List[str]) -> StringColumns`** — subset to the named columns, in the given order.

- `names` — the column names to keep, in the desired output order.

```python
subset = raw.strings().select(["lang", "editor"])
```

**`filter(self, mask: torch.Tensor) -> StringColumns`** — keep the rows where `mask` is true.

- `mask` — a 1-D boolean tensor selecting the rows to keep.

```python
kept = raw.strings().filter(raw.get_boolean("active").tensor())
```

**`show(self) -> None`** — print the columns to stdout (debugging).

```python
raw.strings().show()
```

To encode several string columns, stack the per-column `to_categorical` results:

```python
cat = torch.stack([raw.get_string(n).to_categorical(self.vocabs[n]).tensor() for n in cat_cols], dim=1)  # [N, K] int64
```

---

## Tokenizer

Native text tokenization for `String()` columns. You load a HuggingFace `tokenizer.json` once in `__init__`, then call `.tokenize()` on a string column inside `source()`. The tokenizer.json blob is baked into the compiled `model.pt` — no separate artifact ships to agents and there is no catalog dependency. At training time tokenization runs as a native C++ op (the HuggingFace `tokenizers` Rust library), so no Python runs on the agent.

Migrating from 5.4.x: `build_train`'s `tokenizer=` and `features_emb=` parameters were removed in 6.0.0 (passing either raises `TypeError: build_train() got an unexpected keyword argument`) — a tokenizer is now ordinary state on a [`source=` object](#with-build_train), which also names its own output columns.

### `ifed.Tokenizer`

**`Tokenizer.from_file(path: str, max_len: int) -> Tokenizer`** — load a HuggingFace `tokenizer.json`. Call it in `__init__` and store it on the object that owns the source: the `source=` object under [`build_train`](#with-build_train), the model itself in a hand-written plan.

- `path` — path to a `tokenizer.json`. A relative path resolves against the compile's assets directory, which is the plan directory in directory mode and `Compiler(assets_dir=...)` otherwise.
- `max_len` — fixed sequence length. `tokenize()` pads shorter sequences and right-truncates longer ones to this length.
- **Returns** — a native `torch.classes.ifed.Tokenizer`. The vocabulary is frozen at load time.

```python
self.tok = ifed.Tokenizer.from_file("tokenizer.json", max_len=128)
```

The returned object exposes three accessors, all usable when sizing layers:

**`vocab_size(self) -> int`** — number of tokens in the vocabulary.

**`pad_id(self) -> int`** — the padding token id (used to pad-fill `input_ids`).

**`token_to_id(self, token: str) -> int`** — the id of a token, or `-1` if the vocabulary has no such token.

```python
self.emb = nn.Embedding(self.tok.vocab_size(), 256, padding_idx=self.tok.pad_id())
cls_id = self.tok.token_to_id("[CLS]")   # -1 if absent
```

The embedding table is a normal federated parameter — it trains and averages across agents like any other layer.

### Tokenizing in `source()`

Tokenize a `String()` column with [`StringColumn.tokenize`](#stringcolumn). It returns two tensors, both `[N, max_len]` int64:

- `input_ids` — token ids, pad-filled with `pad_id()`.
- `attention_mask` — `1` for real tokens, `0` for padding (the HuggingFace `BatchEncoding` convention).

`add_special_tokens=True` (the default) honors the tokenizer.json post-processor — for a BERT-style tokenizer this adds `[CLS]`/`[SEP]`. Pass `False` to omit them. Either way, sequences longer than `max_len` are right-truncated.

```python
class Reviews(ifed.Dataset):
    text  = String()
    label = Integer()

class Sentiment(FederatedModel):
    def __init__(self):
        super().__init__(flow=Flow.Train(optimizer=Optimizer.AdamW(lr=2e-5)), batch_size=32)
        self.tok   = ifed.Tokenizer.from_file("tokenizer.json", max_len=128)
        self.emb   = nn.Embedding(self.tok.vocab_size(), 256, padding_idx=self.tok.pad_id())

    def source(self, data: Reviews) -> Dict[str, torch.Tensor]:
        input_ids, attention_mask = data.text.tokenize(self.tok)
        return {"input_ids": input_ids, "attention_mask": attention_mask, "label": data.label.tensor()}
```

Runnable plan: [pytorch-text-session](../../examples/README.md#pytorch).

### With `build_train`

[`ifed.build_train`](../../../examples/pytorch-builder/README.md) has no `__init__` to load the
tokenizer in, so the tokenizer goes on the source. Besides a `Dataset` class and a free
`source()` function, `source=` takes an `ifed.Source` **instance** whose `forward` is the
`source()`: it becomes the model's `src` submodule, so the blob it holds is baked into `model.pt`
and travels to every agent. `ifed.Source` subclasses `torch.nn.Module` and adds nothing to it;
it is the base class `source=` requires, so which of the two roles a module plays is written
down. A module that subclasses `nn.Module` directly is refused, and the message says so.

```python
class Text(ifed.Source):
    def __init__(self, path: str, max_len: int):
        super().__init__()
        self.tok = ifed.Tokenizer.from_file(path, max_len)

    def forward(self, data: Reviews) -> Dict[str, torch.Tensor]:
        input_ids, attention_mask = data.text.tokenize(self.tok)
        return {"input_ids": input_ids, "attention_mask": attention_mask,
                "label": data.label.tensor()}

src  = Text(str(Path(__file__).with_name("tokenizer.json")), max_len=128)
plan = ifed.build_train(net=TextNet(src.tok.vocab_size(), src.tok.pad_id()), source=src,
                        target="label", loss=ifed.Loss.cross_entropy)
```

`forward` is read exactly as a free `source()` is: its annotations name the datasets the plan
reads, `self` aside, however many those are, and it returns one tensor per column. Nothing is tokenized
automatically: which fields are tokenized, and what the columns they produce are called, is all
in the body — which is what lets the net's own parameter names match.

`__init__` runs where you construct the module. In a compiled plan that is inside the plan's own
module body, which the loader runs with the plan directory as the working directory, so a
relative path there resolves against the plan directory — the same place a hand-written model's
`__init__` reads from. Build the plan yourself, in a script or a session, and the working
directory is your own instead, so `Path(__file__).with_name(...)` is the form that is right
either way. Sizing the embedding then reads the tokenizer the source already holds, so nothing
loads it twice.

A vocabulary, a lookup table, a list of thresholds and an ordinary tensor attribute ride along the same
way. Three consequences:

- Everything it holds ships to every agent inside `model.pt`. A 5 MB tokenizer is nothing; a
  500 MB table is a download per agent per round.
- Its parameters are never trained — `strategy.seed` comes from `net=` alone — and state an
  agent mutates during a round stays there: never aggregated, never sent back.
- The source carries preprocessing state; network layers such as `nn.Linear` and `nn.Embedding`
  belong in `net=`. Its dataset views stay on CPU, including on GPU agents and in `plan.loss`.

Local scoring snapshots the source state on the first `plan.loss` call and uses a fresh copy
for each score. Source mutations during scoring do not affect later calls or the original
source object, including when a call fails.

Every tensor returned by `source()` must have the same number of rows. When filtering,
apply the same filter to features, targets and any extra columns. `plan.loss()` checks
row counts before batching and reports mismatched columns, as the agent runtime does.

What `source=` a module refuses, each with the fix in the message:

- a parameter with `requires_grad`. Only `net=` parameters participate in training and
  aggregation; move trainable layers into `net=` and store fixed tables as ordinary CPU tensor
  attributes. Frozen parameters pass this check but still move with the model.
- a scripted or traced module. Its `forward` annotations are gone by then, and a trace could
  never have run over a dataset view. Only `net=` takes a traced module.
- the same object as `net=` — one module cannot both train and transform.
- a module subclassing `nn.Module` directly instead of `ifed.Source`.
- no `forward` at all, which is also what a method named `source()` looks like — the name on
  the class is `forward`.
- a `forward` returning anything but `Dict[str, torch.Tensor]`, the `ifed.Rows` alias.
- a `forward` annotating no `Dataset`, the same refusal a free `source()` gets.

#### CPU tensor state

Store preprocessing tensors as ordinary CPU attributes. They are included in the scripted
`model.pt`, although they are absent from `state_dict()`. Moving the model with `.to(device)`
moves registered buffers and parameters, including frozen ones, but leaves ordinary tensor
attributes on their original device. This keeps source state alongside its CPU dataset views
while `net=` and its training batches use the selected device.

```python
import torch
import ifed

class Samples(ifed.Dataset):
    x = ifed.Float()
    target = ifed.Float()

class ScaledSource(ifed.Source):
    def __init__(self):
        super().__init__()
        self.scale = torch.tensor([[2.0]], device="cpu")

    def forward(self, data: Samples) -> ifed.Rows:
        return {
            "input": data.x.tensor().reshape(-1, 1) @ self.scale,
            "y": data.y.tensor(),
        }

plan = ifed.build_train(
    net=torch.nn.Linear(1, 1),
    source=ScaledSource(),
    target="y",
    loss=ifed.Loss.mse,
)
```

The same convention applies to `ifed.Mapper`. Do not use `register_buffer` or `nn.Parameter`
for CPU preprocessing state: when the model moves to a GPU, those tensors move with it, and
operations combining them with CPU dataset tensors can fail with a device mismatch. A plain
`torch.tensor([[2.0]])` also works when PyTorch's default device is CPU; specifying `device="cpu"`
makes that placement explicit.

#### Binding text columns

Each argument receives the tensor of exactly the same name from Source. Both of these work
without reshaping or dtype conversion:

```python
def forward(self, input_ids: torch.Tensor) -> torch.Tensor: ...

def forward(self, input_ids: torch.Tensor, attention_mask: torch.Tensor) -> torch.Tensor: ...
```

Integer token IDs therefore reach `nn.Embedding` as integers. Source must return the tensors
in the shape and dtype the network expects.

A custom Source must supply all declared arguments, including optional ones. A Dataset
class instead assembles a tabular matrix and requires a single network argument. Additional tensors can be used by loss or evaluation without being network inputs.

A model `torch.jit.script` cannot compile — a Hugging Face class, or anything taking `**kwargs`
— goes in traced, and the trace keeps its argument names so they still bind:

```python
cfg  = BertConfig.from_pretrained("bert-base-uncased", num_labels=2, return_dict=False)
bert = BertForSequenceClassification.from_pretrained("bert-base-uncased", config=cfg).train()
plan = ifed.build_train(net=torch.jit.trace(bert, (ids, mask)), source=src,
                        target="label", loss=ifed.Loss.cross_entropy)
```

`return_dict=False` is what makes the output a tuple, whose first element is read as the
prediction; a traced dict output is refused, and it says so. The trace baking rules apply —
the mode it was traced in, the arguments it was traced with, the branches it took.

A free `source(data: MyDataset) -> Rows` function names its own columns too, and stays the shape
to write when the transform needs no state. It cannot be handed a tokenizer: a tokenizer is
state, and state is what the module shape is for.

---

## Parameter helpers

**`load_params(model: nn.Module, params: Dict[str, torch.Tensor]) -> None`** — load a state dict into the model (`strict=False`). Use inside `load()`.

- `model` — the model to load into (usually `self`).
- `params` — the parameter dict received from the server (`state.params`).

```python
def load(self, state: AgentState) -> None:
  load_params(state.params)
```

**`dump_params(model: nn.Module) -> Dict[str, torch.Tensor]`** — return the model's parameters as detached clones. With FedSGD (`optimizer=None`), returns gradients instead of weights. Frozen parameters (`requires_grad_(False)`) are elided by the compiler, so they never travel. Use inside `dump()`.

- `model` — the model to export from (usually `self`).

```python
def dump(self) -> AgentState:
  sc: Dict[str, float] = {}
  hist: Dict[str, List[float]] = {}
  return AgentState(params=dump_params(), metrics=MetricsBundle(scalars=sc, histograms=hist))
```

---

## Metrics

Agent-side accumulators, filled in `evaluate()` and serialized via `collect()`. All are TorchScript-compatible. See [metrics](metrics.md).

### `MetricsBundle`

**`MetricsBundle(scalars: Dict[str, float], histograms: Dict[str, List[float]])`** — the structured return of `collect()` and the type your `AgentState`/`AggrState` declare for `metrics`. `scalars` holds the suffixed tracked numbers; `histograms` holds per-bin curves (one `List[float]` per key). Read them with `state.metrics.scalars[...]` / `state.metrics.histograms[...]`. `collect()` also fills two optional fields the aggregation helpers consume: `histogram_edges` (bin boundaries per histogram key) and `avg_weights` (the `track_avg` denominator per `_avg` key).

**`bundle.after_train(name)`** / **`before_train(name)`** / **`after_epoch(name, epoch)`** / **`overall(name)`** — one scalar by the name it was tracked under, without the stage prefix or the reduction suffix, so the same call reads an agent bundle and an aggregated one. A missing name raises `KeyError` listing what that stage did report. `overall(name)` reads the keys with no stage prefix: `n`, `loss`. `after_epoch` takes the epoch it reads: one key is written per epoch, so there is no epoch-less form. The general form is **`bundle.scalar(name, at="after_train", epoch=None)`**, where `at` is `"overall"`, `"before_train"`, `"after_epoch"` or `"after_train"`.

**`bundle.histogram(name, at=..., epoch=...)`** / **`bundle.edges(name, ...)`** — one bin-count vector and the bin boundaries recorded with it (`None` if none were). **`bundle.names(at=...)`** and **`bundle.histogram_names(at=...)`** list what a stage reported, prefix and suffix stripped.

**`bundle + other`** — merges `scalars`, `histograms`, `histogram_edges` and `avg_weights` into a new bundle. A `scalars` or `histograms` key present on both sides raises `ValueError` naming the clashing keys instead of overwriting, so the `metrics += classification_metrics(metrics)` idiom fails at the merge when a tracked name collides with a derived one.

### `Metrics`

Generic accumulator with four scalar reductions plus a histogram. Scalar keys in `collect().scalars` are `{stage}_{name}_{suffix}`; the suffix (`_avg`/`_sum`/`_min`/`_max`) tells the server how to aggregate.

Because the key is plain concatenation, every `track_*` raises `ValueError` for a `name` that would forge a key another call owns: one starting with `before_train_`/`after_train_`/`after_epoch_` (the `ctx` supplies the prefix), or one the accumulator's own `update()` writes — see [reserved names](metrics.md#reserved-names). Plain `Metrics` reserves nothing, so `track_sum("n", ...)` there is the FedAvg weight base.

**`register(self, *, avg=None, sum=None, min=None, max=None, histogram=None, weighted=True) -> Metrics`** — declare every name a `build_*` plan's `evaluate` returns, under the way it reduces across agents. Returns `self`, so it chains onto the constructor. Only the builder path needs it: a hand-written plan calls `track_*` directly and registers nothing.

- `avg` / `sum` / `min` / `max` — a plain list of names.
- `histogram` — a dict of name to the `len(counts) + 1` bin boundaries, for a name whose score is a `List[float]` of bin counts: `histogram={"latency": [0.0, 0.5, 1.0]}`. A plain list of names counts the bins with no axis behind them.
- `weighted` — how this call's `avg` names pool, since only an average carries a weight: `True` (the default) weights every score by the rows behind it, so the mean is exact over the population; `False` gives every call and every agent one vote. It covers the whole call, so a plan that wants both registers twice — `register(avg=["acc"]).register(avg=["balance"], weighted=False)` — and `weighted=False` with no `avg` name to apply to raises `TypeError`.

At least one kind is required. A name registered two ways raises `ValueError`, since the agents would then disagree and aggregation would fail.

```python
metrics = ifed.Metrics().register(
  avg=["acc"], sum=["hits"], histogram={"classes": [0.0, 1.0, 2.0, 3.0]},
)
```

**`track(self, name: str, value: Union[float, int, List[float]], ctx: EvalContext, weight: float = 1.0) -> None`** — record one score under the reduction `register` gave that name: a number, or the bin counts for a histogram. `weight` is read only by a row-weighted `avg`. An unregistered name raises `ValueError` listing what is registered. The builder calls this for every name `evaluate` returned, so a plan built with `build_*` never calls it by hand.

**`registered(self) -> List[str]`** — the names `track` accepts, which is what `evaluate` is allowed to return.

**`metric_schema(self) -> Dict[str, Union[str, Tuple[float, ...], None]]`** — a build-time snapshot of unprefixed metric definitions. A scalar maps to its reduction (`"avg"`, `"sum"`, `"min"`, or `"max"`); a histogram maps to a tuple of boundaries, or `None` for an axis-free histogram. Weighted and unweighted averages both use the `"avg"` wire reduction. Built-in accumulators include their own scalar definitions; `BinaryMetrics` also includes ROC histograms when `auc_bins > 0`. Custom accumulators can override this method and extend `super().metric_schema()`. The method runs in Python, outside TorchScript.

```python
metrics = ifed.Metrics().register(avg=["accuracy"], histogram={"age": [0.0, 10.0, 20.0]})
metrics.metric_schema()  # {"accuracy": "avg", "age": (0.0, 10.0, 20.0)}
```

**`track_avg(self, name: str, value: float, ctx: EvalContext, weight: float = 1.0) -> None`** — track a mean: `sum(value * weight) / sum(weight)`.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar to record this call.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.
- `weight` — the denominator contributed by this call (default `1.0` = one call, one vote). Pass the batch's row count to make the mean exact over ragged batches; the accumulated denominator travels in `MetricsBundle.avg_weights` so `aggregate_metrics` pools across agents exactly instead of averaging per-agent means. Must be finite and non-negative — a negative, NaN or infinite weight raises `ValueError` (note that under TorchScript `1.0 / 0.0` yields `inf` instead of raising).

```python
self.metrics.track_avg("mse", F.mse_loss(out, tgt).item(), ctx)
self.metrics.track_avg("mse", F.mse_loss(out, tgt).item(), ctx, weight=float(tgt.numel()))
```

**`track_sum(self, name: str, value: float, ctx: EvalContext) -> None`** — track a sum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar to add this call.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_sum("n_outliers", 3.0, ctx)
```

**`track_min(self, name: str, value: float, ctx: EvalContext) -> None`** — track a running minimum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar compared against the current minimum.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_min("best_loss", loss.item(), ctx)
```

**`track_max(self, name: str, value: float, ctx: EvalContext) -> None`** — track a running maximum.

- `name` — the metric name (becomes part of the collected key).
- `value` — the scalar compared against the current maximum.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_max("peak_reward", reward.item(), ctx)
```

**`track_histogram(self, name: str, values: List[float], ctx: EvalContext) -> None`** — accumulate a per-bin list, summed element-wise across calls and (after `aggregate_metrics`) across agents.

- `name` — the histogram name (stage-prefixed in the collected key).
- `values` — the per-bin list; the same call site must always produce the same length.
- `ctx` — the `EvalContext` (stage/epoch) used to prefix the key.

```python
self.metrics.track_histogram("score", [3.0, 7.0, 12.0], ctx)
```

**`collect(self) -> MetricsBundle`** — bundle all tracked metrics (`scalars` + `histograms`) for `dump()`.

```python
return AgentState(params=dump_params(), metrics=self.metrics.collect())
```

### `BinaryMetrics`

**`BinaryMetrics(threshold: float = 0.0, auc_bins: int = 0)`** — binary classification confusion matrix, optionally with a score histogram for ROC-AUC and PR-AUC. Subclass of `Metrics` (so `track_*`/`collect` are available). Reserves `n`, `tp`, `fp`, `tn`, `fn`, `roc_pos`, `roc_neg` for `update()` — the last two regardless of `auc_bins`.

- `threshold` — decision boundary applied to the raw logits in `update()`: a row is predicted positive when `logit > threshold`. The default `0.0` corresponds to a sigmoid probability of 0.5 (since `sigmoid(0) = 0.5`); raise it to demand more confidence before predicting positive, lower it to predict positive more readily.
- `auc_bins` — number of equal-width buckets over `sigmoid(logit)` for the score histogram. `0` (default) tracks only the confusion matrix. When `> 0`, `update()` also accumulates one `roc_pos`/`roc_neg` `List[float]` per stage under `collect().histograms` (keys `{stage}roc_pos`/`{stage}roc_neg`), each summed element-wise across agents so [`classification_metrics`](#server-side-aggregation) adds pooled `roc_auc` and `pr_auc` (exact up to bin resolution — ≈1e-3 at 100, ≈1e-4 at 500). The histograms stay in the aggregated bundle and survive the `+=` merge, so your script can read them from `task.result()` to plot the curve.

**`update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate TP/FP/TN/FN/N, plus the score histogram when `auc_bins > 0`.

- `logits` — raw pre-sigmoid model outputs; thresholded at `threshold` for the confusion matrix, binned through `sigmoid` for the histogram.
- `targets` — ground-truth labels (`0`/`1`).
- `ctx` — the `EvalContext` (stage/epoch) for this call.

```python
self.metrics = BinaryMetrics(auc_bins=100)   # omit auc_bins for confusion matrix only
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["target"], ctx)
```

Derive `accuracy`/`precision`/`recall`/`f1`/`fpr`/`fnr`/`tnr` (and `roc_auc` + `pr_auc` when `auc_bins > 0`) on the server with [`classification_metrics`](#server-side-aggregation); pass `target_tpr=` there to also pick a deployment threshold at a target recall.

### `MulticlassMetrics`

**`MulticlassMetrics(num_classes: int)`** — per-class confusion counts. Reserves `n`, `correct` and per-class `tp_{i}`/`fp_{i}`/`fn_{i}` for `update()`.

- `num_classes` — the number of classes.

**`update(self, logits: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate per-class counts.

- `logits` — `[batch, num_classes]` raw scores.
- `targets` — `[batch]` class indices.
- `ctx` — the `EvalContext` (stage/epoch) for this call.

```python
self.metrics = MulticlassMetrics(num_classes=10)
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["label"].long(), ctx)
```

Derive with [`multiclass_metrics(metrics, num_classes)`](#server-side-aggregation).

### `RegressionMetrics`

**`RegressionMetrics()`** — squared/absolute error + target stats. Reserves `n`, `se`, `ae`, `target_sum`, `target_sq_sum` for `update()`.

**`update(self, predictions: torch.Tensor, targets: torch.Tensor, ctx: EvalContext) -> None`** — accumulate error sums.

- `predictions` — the model's predicted values.
- `targets` — the ground-truth values.
- `ctx` — the `EvalContext` (stage/epoch) for this call.

```python
self.metrics = RegressionMetrics()
def evaluate(self, output, data, ctx: EvalContext) -> None:
  self.metrics.update(output, data["target"], ctx)
```

Derive `mse`/`mae`/`r2` with [`regression_metrics`](#server-side-aggregation).

---

## Server-side aggregation

Used in your module-level `aggregate()` callback. See [metrics](metrics.md) and [server callbacks](server-callbacks.md).

Each `*_metrics` function derives one group per stage prefix — no prefix, `before_train_`, `after_train_`, `after_epoch_`, `after_epoch_{i}_` — so a name that merely ends in `n`, such as a tracked `train_n`, is not a group. A bare `n` carrying none of the counts a function reads (the FedAvg weight base) derives nothing.

**`aggregate_metrics(metrics_list: list[MetricsBundle]) -> tuple[MetricsBundle, list[float]]`** — merge per-agent bundles: `scalars` by suffix (`_sum`→sum, `_avg`→avg, `_min`→min, `_max`→max, suffixes stripped), `histograms` element-wise sum (mismatched lengths raise `ValueError`). Returns the pooled raw counts; turn them into metrics with a `*_metrics` function.

- `metrics_list` — the per-agent bundles (`[s.metrics for s in agent_states]`). Every bundle must carry the same `histograms` key set; surviving bundles must also agree on `scalars` and `avg_weights` keys. A ragged bundle raises `ValueError` naming the divergent keys and which bundles hold or lack them.
- Histogram boundaries must be finite, strictly increasing, and have one more entry than the bin counts. Malformed boundaries skip the entire bundle with a `RuntimeWarning`. Among valid bundles, only the largest group agreeing on boundaries is pooled; a tie or no survivors raises `ValueError`. Missing boundaries form their own group. This helper has no plan reference; builder strategies validate declared boundaries before calling it.
- Returned weights keep the original input order, with `0.0` for each skipped bundle, so passing them to `weighted_fedavg` also excludes that agent's model update. Zero-weight agents do not vote on the parameter schema when positive-weight agents survive.
- `_avg` pooling is `sum(value * weight) / sum(weight)` over the bundles' `avg_weights` denominators (`collect()` fills them); a bundle with no weight for a key counts as weight `1.0`, so bundles that carry none at all (hand-built) pool to an equal-weight mean. A non-finite or negative weight raises `ValueError` naming the bundle index.
- **Returns** — a `(bundle, weights)` tuple: the aggregated `MetricsBundle` plus the per-agent `weights`. The weights are **raw sample counts**, not normalized — each is the agent's `n`, and only an `n` tracked with `track_sum` (i.e. an `n_sum` key) qualifies. The round's own `n` — the count the gradient was taken over — wins; the latest evaluation stage's `n` stands in only when no agent reports a round `n`, and it tracks dataset size only while every agent evaluates the same fraction. An `n` tracked with any other reduction is ignored and the whole population falls back to uniform `1.0` weights. Pass them straight into `weighted_fedavg`, which normalizes them to sum to 1 internally.

```python
metrics, weights = aggregate_metrics([s.metrics for s in agent_states])
metrics += multiclass_metrics(metrics, 3)
```

**`weighted_fedavg(param_dicts: list[dict[str, torch.Tensor]], weights: list[float], max_skipped: float = 1.0) -> dict[str, torch.Tensor]`** — weighted average of parameter dicts.

- `param_dicts` — the per-agent parameter dicts (`[s.params for s in agent_states]`).
- `weights` — the per-agent row counts, in the same order as `param_dicts` (normalized internally to sum to 1).
- **Returns** — the averaged parameter dict, ready to store on the new `ServerState`.
- **`max_skipped`** — how much of the round may be skipped before the round fails, as a share of `param_dicts`. `1.0` here averages whatever is left; `FedAvg(max_skipped=)` and `FedSgd(max_skipped=)` pass their own, which defaults to half. Skipping keeps one bad agent from failing a round, and this keeps a round that is mostly bad from passing as an average of it.
- **Raises** — `ValueError` only where no single agent is to blame: an empty `param_dicts`, no result surviving the skips below, more of them skipped than `max_skipped` allows, surviving weights that sum to zero or overflow a float when summed, and a parameter schema split with no majority (two different nets in one round is a task bug, not one bad agent).
- **Skips an unusable agent result** rather than fail the round, warning (`RuntimeWarning`) with the index and the reason: `params=None` or an empty params dict, a nan or inf under any key (the whole result is dropped, not just that key), a weight that is negative, not finite or not a number, no weight at all (a `weights` shorter than `param_dicts`), a weight a millionfold over the round's own median (an agent that outweighs its whole round *is* the average, not a share of it), or a parameter schema — names, shapes, dtypes — that the majority of the round disagrees with. The skipped agent's weight leaves the divisor too, so the survivors keep their relative shares, and a weight with no agent behind it is dropped the same way.

```python
params = weighted_fedavg([s.params for s in agent_states], weights)
```

**`classification_metrics(bundle: MetricsBundle, target_tpr: float | None = None) -> MetricsBundle`** — add `accuracy`/`precision`/`recall`/`f1` plus the rates `fpr` (`fp/(fp+tn)`), `fnr` (`fn/(fn+tp)`) and `tnr` (`tn/(tn+fp)`) from binary confusion counts, plus `roc_auc` (trapezoidal ROC area) and `pr_auc` (average precision) when a score histogram (`BinaryMetrics(auc_bins>0)`) is present. `recall` already serves as TPR, so no `tpr` key is emitted. Returns **only** the derived scalars (empty histograms); merge it into the aggregated bundle with `+=`: `metrics += classification_metrics(metrics)`.

- `bundle` — the aggregated `MetricsBundle` from `aggregate_metrics`.
- `target_tpr` — when set (requires `auc_bins>0`), also selects an operating point from the pooled ROC histogram: the highest threshold whose pooled TPR still clears `target_tpr`. Adds `tuned_threshold` (the threshold **as a logit**, ready for `BinaryMetrics(threshold=...)`), `tuned_tpr` and `tuned_fpr` per stage — `metrics += classification_metrics(metrics, target_tpr=0.95)`.
- `roc_auc`/`pr_auc` are `0.0` if a stage saw only one class. The `roc_pos`/`roc_neg` histograms stay in the aggregated bundle and survive the `+=` merge (read them from `task.result()` to plot the curve).
- **Requires** — a non-zero `n` plus at least one of `tp`/`fp`/`tn`/`fn` under the same prefix.

**`multiclass_metrics(bundle: MetricsBundle, num_classes: int) -> MetricsBundle`** — add `accuracy`, per-class `precision_{i}`/`recall_{i}`/`f1_{i}`, and `macro_*` from per-class confusion counts.

- `bundle` — the aggregated `MetricsBundle`.
- `num_classes` — the number of classes.
- **Requires** — a non-zero `n` plus `correct` under the same prefix.

```python
metrics, weights = aggregate_metrics(ms)
metrics += multiclass_metrics(metrics, 10)
```

**`regression_metrics(bundle: MetricsBundle) -> MetricsBundle`** — add `mse`/`mae`/`r2` from error sums. Call as `metrics += regression_metrics(metrics)`.

- `bundle` — the aggregated `MetricsBundle` from `aggregate_metrics`.
- **Requires** — a non-zero `n` plus `se` or `ae` under the same prefix.

---

## Local testing

From the `ifed.player` package — eager-mode helpers for play mode and ad-hoc runs. See [server callbacks — play mode](server-callbacks.md#play-mode).

**`play(plan_dir_or_file: str, agents: int | list[dict[str, list | str]] | None = None, iterations: int = 1, work_dir: str | None = None, *, device: str = "auto") -> ServerState`** — compile the plan and run the full pipeline (`init` → `prepare` → agent training → `aggregate` → `finalize`) in one process.

- `plan_dir_or_file` — path to the plan file (`__file__`) or its directory.
- `agents` — the agents to simulate, in one of two forms. A number is that many agents holding no data of their own (`agents=2`, for a plan whose datasets generate their rows). A list is one `{dataset_name: source}` dict per agent, so its length is the agent count; a `source` is either `[record_dict, ...]` written here or a path to a parquet file. One agent can hold both kinds, one per dataset. With no `agents` at all, one agent holding nothing.
- `iterations` — number of rounds to run.
- `work_dir` — directory to keep artifacts in; a temp dir is used when `None`.
- `device` — `"auto"` (default), `"cpu"`, `"mps"`, or `"cuda"`. Explicit devices must be available. The same option is supported by `play_plan`, `run_plan`, and local `ifed.submit`/`ifed.session`; see [local device selection](gpu.md#local-execution).
- **Returns** — the final `ServerState` after the last iteration (inspect `.params`/`.metrics` at the call site).

```python
if __name__ == "__main__":
  play(agents=[{"Iris": [
    {"sepal_length": 5.1, "sepal_width": 3.5, "petal_length": 1.4, "petal_width": 0.2, "species": 0},
  ]}], iterations=2)
```

**`play_agent(plan_dir_or_file: str, agent_state: AgentState, dataset: tuple[str, list], *, device: str = "auto") -> AgentState`** — run just one agent's training loop once, with the same device choices as `play`.

- `plan_dir_or_file` — path to the plan file (`__file__`) or its directory.
- `agent_state` — the incoming `AgentState` (use `AgentState(params={}, metrics=MetricsBundle(scalars={}, histograms={}))` to start fresh). An empty `params` going *in* means "no weights to load"; an agent sending one *back* is an unusable result the round skips, as `weighted_fedavg` above describes.
- `dataset` — `(name, [record_dict, ...])` for the single agent.
- **Returns** — the `AgentState` the agent would upload (`dump()` output) after one local training pass.

```python
result = play_agent(__file__, AgentState(params={}, metrics=MetricsBundle(scalars={}, histograms={})), ("Iris", records))
```

---

## See also

- [Model](model.md) · [Datasets](datasets.md) · [Transforming data](virtual-datasets.md) · [Federate config](federate-config.md) · [Metrics](metrics.md) · [Server callbacks](server-callbacks.md)
- [Pitfalls](pitfalls.md) — TorchScript constraints that shape these APIs.
