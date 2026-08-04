# Functional PyTorch SDK Design — `ifed.FunctionalModel`, `ifed.Plan`, `ifed.TaskScope`

[IFED](../../README.md) / [Docs](../README.md) / [Platform developers](README.md) / Functional SDK

Status: **design only — nothing here is implemented.** Target branch `yuraaka/task-sdk-python`.

A Python API for building a federated task from **plain functions and an existing
PyTorch module**, and for driving its iterations manually from a client loop. The
user writes no classes except the dataset schema. Internally the declaration is
transformed into today's [`ifed.FederatedModel`](../tasks/pytorch/sdk-reference.md)
plan form and compiled by the existing `ifed_compiler` pipeline — this is a
**front end over the current contract, not a new execution path**.

---

## 1. Goals and non-goals

**Goals**

- Compose a federated model from free functions: `source`, `forward`, `loss`, plus
  optional server callbacks. No user-written model class.
- Accept an existing `nn.Module` — one the user wrote, or one from a library
  (`timm.create_model`, `torchvision.models`) — with its pretrained weights.
- Let a client own the iteration loop and thread state itself, switching between
  a local emulation and a real deployment by changing one constructor.
- Reuse existing vocabulary wherever it exists. Net new user-visible surface is
  intended to be small.

**Non-goals**

- Replacing the class-based `FederatedModel` form. Both remain; the generated plan
  *is* the class form, so the escape hatch is a readable file.
- Supporting models that neither script nor trace. See §3.1.
- `Flow.Collect`. It means "neither train nor evaluate", which no `eval_frac` value
  expresses (D17), so collection-only runs stay class-form work. `Flow.Evaluate` *is*
  reachable, as `eval_frac=1`.
- Kotlin engine support. `Plan.engine` is a discriminator only.

---

## 2. Decisions

| # | Decision | Rationale |
|---|---|---|
| D1 | Design against **this** repo's stepwise contract (`afterIteration` compare-and-set), not a port of the `ifed2` checkout | `ifed2` is a diverged checkout of the same repo with a different driver contract (round-input push). Owner decision. |
| D2 | **One data-binding vocabulary**: signature-driven, via `source` with Dataset-annotated parameters | The repo already replaced field-list binding (`inputs=`/`target=`) with signature-driven binding. Two vocabularies would dead-end multi-dataset. |
| D3 | **No user-written classes** except `ifed.Dataset` subclasses | Owner decision. The schema stays a class: field names must be committed source (§3.2). |
| D4 | Callback names and signatures **mirror the existing contract** — `source`/`forward`/`loss` from `FederatedModel`, `init`/`prepare`/`aggregate`/`finalize` from the module-level plan callbacks | Zero new vocabulary; docs, examples and error messages transfer; the generated plan reads as idiomatic house style. |
| D5 | Metrics reuse the existing accumulators (`ifed.MulticlassMetrics` etc.) and `MetricsBundle` | Consistency with the class form. Costs correctness today — see §8, Prompt 2. |
| D6 | `flow` and `batch_size` are supplied at **task creation**, not at model declaration | Most of `Flow` lands in `config.json` and is read by the agent at runtime, so it need not be baked in. One exception in §3.4. |
| D7 | Server callbacks take and return the **state dict**, never IFED structs | The four state NamedTuples are generated. The user's only struct is `ServerState`, with exactly three fields. |
| D8 | The dict of tensors is called **`state`**; `ServerState` is the struct holding `state` + `metrics` + `round` | Owner decision. Avoids "params" meaning two things. |
| D9 | `ifed.Plan` is a **separate object** from `ifed.FunctionalModel` | They map onto the two real artifacts: the agent bundle (`model.pt` + `config.json`) and the server bundle. |
| D10 | `TaskScope` is the context manager and **stops its tasks on exit** | Owner decision. Trade-off in §6.3. |
| D11 | No separate `plan.compile()` | Total wall-clock is identical, and D6 makes `flow` a compile input, so a pre-`new_task` compile would have to take `flow=` anyway. Replaced by an internal cache (§6.2). |
| D12 | An optional **`evaluate=`** free function on `FunctionalModel`, receiving the metrics accumulator | `metrics=` alone exposes only the accumulator's own numbers, and the generated `evaluate` is closed, so a custom scalar or histogram would be inexpressible. §4.3's own loop breaks on `metrics["loss"]`, which nothing can produce otherwise (§4.4). Owner decision. |
| D13 | **`eval_frac` alone controls evaluation**, defaulting to `0` (train only) regardless of what the model declares. Asking for evaluation — `eval_frac > 0` — while the model has neither `metrics=` nor `evaluate=` is a **generation-time error** | A default that changed with the model's shape would be invisible action at a distance. A fixed default plus a loud failure gives the same protection against the silent case (evaluation configured but nothing to collect, or metrics declared but never fed) while keeping the rule readable off the call site. Owner decision. |
| D14 | Agent requirements move to **`new_task(requires=Requirements(...))`** | `task.yaml` is gone (§4.3), and its `gpu`/`gpuMemoryMb`/`cpuCount`/`memoryMb`/`os`/`arch`/`engineVersion`/`runtimeVersion` block has to land somewhere or the capability is lost. Per-task, because it describes what this computation needs, not what the fleet looks like. Owner decision. |
| D15 | **Datasets are inferred** from the `Dataset` annotations on `source` (D2). Only a non-default availability policy — `min_count`, `slice`, `version` — needs stating, and that override sits on the **scope** | Nothing has to name a dataset twice: the signature already says which the task consumes, and `TaskRunCmd` already derives `DataAvailabilityPolicy(name, null, 1, fields, null)` when `task.yaml` omits its `datasets:` block, so this matches existing behaviour rather than inventing any. The override belongs to the data landscape rather than to one task, so N tasks over one scope state it once. Owner decision. |
| D16 | Training settings are **flat kwargs on `new_task`** — `optimizer=`, `local_epochs=`, `shuffle=`, `eval_stage=`, `eval_frac=` — with no `Flow.Train` wrapper | `Flow.Train` is a bag of settings, not a type worth naming, and nesting it buries the field most tasks change. Owner decision. |
| D17 | **`eval_frac` selects the flow**: `0` = train only, `1` = evaluate only, anything between = train then evaluate | Recovers `Flow.Evaluate` with no discriminator, because the fraction already means "how much data evaluation gets" — none, all, or some. `0` and `1` are exactly the values `dataset_frac` forbids (`config.py:203`, `config.cpp:73`), so the sentinels cannot collide with a real fraction. `Flow.Collect` stays unsupported: it is "neither train nor evaluate", which no fraction expresses. Owner decision. |
| D18 | **`cardinality` moves to the scope**: explicit on `FederatedTaskScope`, and `len(datasets)` on `LocalTaskScope` | On the task it admits a contradiction — `LocalTaskScope(datasets=[a, b])` with `new_task(cardinality=5)` cannot be honoured, since the client supplied two agents' worth of data. On the scope it is unrepresentable locally and explicit remotely. Owner decision. Consequence: `population`/`version`/`assign_separation` describe the same cohort and are arguably in the wrong place too, and one cardinality per scope means N cohorts of differing size need N scopes rather than N tasks (§6.2 still shares the compile). |
| D19 | **The scope owns the cohort**: `population`, `version`, `cardinality`, `assign_separation` and `requires` are all `FederatedTaskScope` arguments, leaving `new_task` to describe only the computation | They answer one question — *which agents* — and none of them means anything for `LocalTaskScope`, which has no agents to select. Splitting them across two objects made `new_task` a mix of cohort and computation. Owner decision. Consequence: a cohort is now a scope, so N cohorts need N scopes; the compile cache has to sit above the scope or N cohorts would mean N compiles (§6.2). |

---

## 3. Constraints that shape the design

Verified against source on branch `yuraaka/task-sdk-python`.

### 3.1 TorchScript is mandatory

`compile_plan` calls `torch.jit.script(wrapper)`
(`engine/pytorch/python/compiler/src/ifed_compiler/__init__.py:46`) and the agent
executes the resulting `model.pt` through a C++ libtorch loop with **no Python at
training time**. There is no eager fallback.

The compiler transpiles **source** with libcst (`extract.py`, `transpile.py`,
`rewriter.py`, `analyze.py`), which is why the design generates a plan *file*
rather than passing objects.

Practical consequence: hand-written MLP/CNN, `nn.Sequential`, torchvision and
`timm` (with `scriptable=True`) generally work. HuggingFace `transformers`
generally does not and must go through `torch.jit.trace`.

### 3.2 The dataset schema must be committed source

Field access is rewritten at compile time (`d.price` → `d.get_float("price")`) and
TorchScript has no dynamic attribute access. Schema field names also drive the
task's `dataAvailability` agent-matching policy — and matching is by field **name
only, never type**. So the schema class is irreducible (D3).

`data.tensors()` is a **compiler intrinsic, not a Python method**, and it returns
non-string fields only (`sdk/src/ifed/types.py:122`) — any schema with a `String`
field needs an explicit `source`.

### 3.3 Where each callback runs

- `init` is **client-side only**. `extract_server` deletes it from the server plan
  and the compiler calls it locally to write `init_state.pt`
  (`ifed_compiler/__init__.py:64-74`, `extract.py:50-53`).
- `prepare` / `aggregate` / `finalize` run server-side and are resolved **by
  module-level name**: `run_phase` does `getattr(merged_module, name)` over a
  module merged from the server bundle's `.py` files, recovering state types via
  `get_type_hints` (`engine/pytorch/python/server/src/ifed_server/phases.py`).

  Because this design already generates a plan file, the user's server callbacks
  are **spliced in as source** and found by that same `getattr`. No cloudpickle and
  no platform change is required. Server callbacks are never scripted, so
  comprehensions, lambdas and `sorted()` are legal in them.

### 3.4 What `flow` bakes into the artifact

`FederateConfig` is serialized into `config.json`, which the agent reads at
runtime. So optimizer type, learning rate, `local_epochs`, `shuffle`, `batch_size`
and eval stages are all late-bound (D6).

**The one structural bit:** `optimizer=None` (FedSGD) makes `dump_params` return
*gradients* instead of weights, and `dump` is compiled into `model.pt`. So the
FedSGD-vs-local-optimizer choice must be known when the plan is compiled — which
under D6 is at `new_task`, so this is satisfied.

### 3.5 Codegen placement

The generated plan **must** go to `<plan_dir>/.ifed-build/plan/`.
`shutil.rmtree(output_dir)` at `ifed_compiler/__init__.py:21` runs *after*
`_load_plan`/`detect` and *before* `extract_server`/`transpile`, so generating into
`output_dir` deletes its own input mid-compile. A dot-prefixed subdirectory is
invisible to `_load_plan`'s glob, the rewriter's glob, `extract_server`'s glob and
the non-`.py` symlink loop.

### 3.6 Two sharp edges to design around

- **`extract_server` deletes *every* function named `init`**, with no scope check
  (`extract.py:50-53` — `leave_FunctionDef` matches any `FunctionDef`). `init` must
  be a reserved name for user helpers.
- **Module-level imports survive into the server plan.** The model class body is
  stubbed to `pass` but imports remain, and `phases.py` exec's the result inside the
  executor. A top-level `import timm` compiles clean then `ModuleNotFoundError`s in
  every server phase. Generated and user code must keep such imports
  **function-local** — already universal house style in the shipped examples.

---

## 4. User-facing API

### 4.1 Declaration

```python
import ifed, timm, torch, torch.nn as nn
from typing import Dict

class Xray(ifed.Dataset):                     # the only class the user writes
  image = ifed.Float(3, 224, 224)
  label = ifed.Integer()

# --- the module: either a library instance ... ---
net = timm.create_model("resnet18", pretrained=True, num_classes=3, scriptable=True)

# --- ... or a class you wrote (source available -> spliced, no side artifact, §5.2) ---
class Net(nn.Module):
  def __init__(self):
    super().__init__()
    self.tok = ifed.Tokenizer.from_file("tokenizer.json", max_len=32)
    self.emb = nn.Embedding(self.tok.vocab_size(), 16, padding_idx=self.tok.pad_id())
    self.fc = nn.Linear(16, 3)
  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc(self.emb(x).mean(dim=1))


# `module` is optional (0..1); datasets are 1..N.
def source(module: Net, data: Xray) -> Dict[str, torch.Tensor]:
  return {"x": data.image.tensor(), "y": data.label.tensor()}

def forward(module: Net, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return module.forward(data["x"])

def loss(output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
  return nn.functional.cross_entropy(output, data["y"].long())


model = ifed.FunctionalModel(
  module=net,
  source=source,
  forward=forward,
  loss=loss,
  metrics=ifed.MulticlassMetrics(num_classes=3),
  evaluate=evaluate,                  # optional, see §4.4
)
```

### 4.2 Server callbacks and the plan

All three take and return the plain state dict (D7). Every one is defaulted.

```python
def prepare(state: Dict[str, torch.Tensor]) -> Dict[str, torch.Tensor]:
  return state                                                   # default: identity

def aggregate(contributions: list[tuple[float, Dict[str, torch.Tensor]]]
              ) -> Dict[str, torch.Tensor]:
  return ifed.weighted_fedavg(contributions)                      # default

def finalize(state: Dict[str, torch.Tensor],                       # previous global
             update: Dict[str, torch.Tensor],                      # reduced
             round: int) -> Dict[str, torch.Tensor]:
  return update                                                    # default: FedAvg
  # FedSGD: return {k: v - lr * update[k] for k, v in state.items()}

plan = ifed.Plan(model=model, prepare=prepare, aggregate=aggregate, finalize=finalize)
```

Weights come from `aggregate_metrics`, which returns `(bundle, weights)`
(`sdk/src/ifed/metrics.py:479`). Weights are non-uniform only when an `n_sum`
scalar is present (`metrics.py:386-402`, `:473-477`); otherwise `[1.0] * n`.
**The generator always emits `n_sum` from a row count**, so sample weighting works
without the user knowing the mechanism.

`aggregate` takes **one list of `(weight, state)` pairs**, not two parallel lists.
That keeps a weight bound to the contribution it describes — today's
`weighted_fedavg` indexes `weights[i]` against `param_dicts[i]` with no length
check, so parallel lists mis-weight silently if they ever diverge. It is also the
shape the class form already has: its `aggregate(agent_states)` is a single list
whose elements bundle params with the metrics the weights derive from. A bare tuple
rather than a named struct keeps D7 intact.

Cost: `ifed.weighted_fedavg` gains a paired overload alongside its existing
`(param_dicts, weights)` form. Additive and back-compatible — the class form and
the shipped examples keep working unchanged.

### 4.3 Driving iterations

```python
with ifed.FederatedTaskScope(                     # the cohort (D19); or
    server=...,                                   # ifed.LocalTaskScope(datasets=[...]),
    population=cohort.population.name,            # where cardinality is len(datasets)
    version=cohort.population.version,            # and none of the rest applies
    cardinality=cohort.size,
    assign_separation=cohort.separation,
    requires=ifed.Requirements(gpu=False, memory_mb=512),
) as scope:
  task = scope.new_task(                          # compiles here (D6, D11); computation only,
    plan=plan,                                    #   the cohort lives on the scope (D19)
    batch_size=32,                                # default None = one batch of everything
    optimizer=ifed.Optimizer.AdamW(lr=1e-3),      # default None = FedSGD (D16, flat)
    local_epochs=1,                               # default 1
    shuffle=True,                                 # default True
    eval_stage=ifed.EvalStage.AFTER_TRAIN,        # default AFTER_TRAIN
    eval_frac=0.2,                                # default 0 = train only (D13);
                                                  #   also picks the flow (D17)
  )

  while True:
    state, metrics = task.iterate_next()   # continue from the server's own state
    if metrics["loss"] < tol:
      break

  # Steering training is the one case that names a state, because it is a state
  # the client produced rather than one the server already holds:
  #   state, metrics = task.iterate_next({k: v * 0.99 for k, v in state.items()})
```

`iterate_next` returns `ServerState.state` and `ServerState.metrics` unpacked.
`round` is available as `task.round`. Under FedSGD, `state` holds gradients — the
return **type never changes with config**; only its meaning does.

Calling it with **no argument** is the common case and sends no state at all: the
driver continues from the state the previous iteration produced (§7). An argument
means "I changed this", which costs an upload via `GET /driver/v1/uploads`. The
value returned by `iterate_next` is downloaded through a signed, expiring locator
and is **not** something the SDK can hand back — passing it in would be an upload
of bytes the server already has.

Under **FedSGD** (`optimizer=None`, which requires `local_epochs == 1`)
the argument stops being optional. `dump_params` then returns gradients rather than
weights, so the client holds the weights and owns the optimizer:

```python
weights = model.init_state()     # see §9: the module's parameters, no accessor today
velocity = {}
for step in range(20):
    grads, metrics = task.iterate_next(weights)   # in: weights, out: gradients
    lr = 0.05 * (0.95 ** step)                    # schedule lives here, not in the plan
    for k, g in grads.items():
        velocity[k] = 0.9 * velocity.get(k, torch.zeros_like(g)) + g
        weights[k] = weights[k] - lr * velocity[k]
```

`state = None` cannot seed this loop: gradients are all that come back, so there
would be nothing to apply them to. Worked through in
[`examples/pytorch-functional`](../../examples/pytorch-functional).

### 4.4 Collecting metrics (D12)

Nothing can be collected from `forward` or `loss`. `track_*` needs an `EvalContext`
to key the metric by stage (`config.py:6-8`; `_stage_prefix` in `metrics.py`), and
only `evaluate` is handed one — `loss(output, data)` has no stage to name. So a
metric derived from the loss is **recomputed** inside `evaluate`, over the eval
fraction at the declared stages, and is therefore *not* the training loss. This is
what the SDK's own `BinaryMetrics` docstring shows (`metrics.pyi:129-132`).

**`eval_frac` is the only control (D13).** It defaults to `0` — train only — and that
default is fixed: it does not shift according to whether the model declared `metrics=`
or `evaluate=`. Evaluation is opted into by setting it, and `eval_stage` says at which
stages the hook runs.

The two must agree, and disagreement is rejected rather than absorbed. Asking for
evaluation (`eval_frac > 0`) from a model with neither `metrics=` nor `evaluate=` is a
generation-time error: there would be nothing to collect. The reverse — declaring
`metrics=` with `eval_frac=0` — is the same mistake seen from the other side, since
the accumulator is only ever fed from inside `evaluate()`, so it too should be
rejected rather than left to produce an empty bundle.

Left silent, either way ends as a `KeyError` in the client loop, far from the cause.

Note that `evaluate` names two different things: `FunctionalModel(evaluate=fn)` is
*what to compute*, and the flat `eval_stage`/`eval_frac` are *when and on how much*.

`evaluate=` is optional; omitted, the generated body is just
`metrics.update(output, target, ctx)`. Supplied, it replaces that body and receives
the accumulator:

```python
def evaluate(module, output, data, metrics, ctx) -> None:
  metrics.update(output, data["label"].long(), ctx)
  metrics.track_avg("loss", float(loss(output, data)), ctx)   # the free function, reused
  metrics.track_histogram("confidence", output.softmax(-1).max(-1).values.tolist(), ctx)
```

Free functions pay off here: the class form must duplicate the loss expression,
because `loss()` is a method it does not call again, whereas `loss` is simply in
scope. Without D12 the loop in §4.3 could not be written at all.

---

## 5. The transform

`FunctionalModel` + `Plan` are pure declarations. `new_task` generates a plan
directory and hands it to the existing `compile_plan`.

### 5.1 Generated plan (sketch)

```python
# <plan_dir>/.ifed-build/plan/plan.py — GENERATED, do not edit
from typing import Dict, List, NamedTuple, Optional
import torch, torch.nn as nn
from ifed import (Dataset, Float, Integer, FederatedModel, Flow, Optimizer,
                  MetricsBundle, MulticlassMetrics, aggregate_metrics, weighted_fedavg)

class Xray(Dataset):                       # re-rendered from the schema
  image = Float(3, 224, 224)
  label = Integer()

# user functions, spliced verbatim, with a comment carrying their original file:line
def source(module, data: Xray) -> Dict[str, torch.Tensor]: ...
def forward(module, data: Dict[str, torch.Tensor]) -> torch.Tensor: ...
def loss(output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor: ...

class AgentState(NamedTuple):
  state: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle

class AggrState(NamedTuple):
  state: Dict[str, torch.Tensor]
  metrics: MetricsBundle

class ServerState(NamedTuple):             # exactly three fields (D8)
  state: Optional[Dict[str, torch.Tensor]]
  metrics: MetricsBundle
  round: int

class InterState(NamedTuple):
  round: int


class FunctionalPlan(FederatedModel):
  def __init__(self):
    super().__init__(flow=Flow.Train(optimizer=Optimizer.AdamW(lr=0.001)), batch_size=32)
    self.net = ...                         # §5.2
    self._m = MulticlassMetrics(num_classes=3)
    self.rows: int = 0

  def source(self, data: Xray) -> Dict[str, torch.Tensor]:
    self.rows = data.len()                 # -> n_sum -> FedAvg weights
    return source(self.net, data)          # extras ride at the CALL SITE (§5.3)

  def forward(self, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return forward(self.net, data)

  def loss(self, output: torch.Tensor, data: Dict[str, torch.Tensor]) -> torch.Tensor:
    return loss(output, data)

  def evaluate(self, output, data, ctx) -> None:
    evaluate(self.net, output, data, self._m, ctx)   # or just self._m.update(...) (D12)

  def load(self, state: AgentState) -> None: ...     # generated parameter paths
  def dump(self) -> AgentState: ...                  # + n_sum

# init runs client-side only (§3.3); prepare/aggregate/finalize spliced as source
def init(dir): ...
def prepare(server_state: ServerState): ...
def aggregate(agent_states: list[AgentState]) -> AggrState: ...
def finalize(aggr: AggrState, inter: InterState) -> ServerState: ...
```

### 5.2 Two module modes

| `module=` input | Mechanism |
|---|---|
| A class whose source is available | Splice the class into the generated plan; annotate `module` concretely. **No side artifact.** |
| A library instance (`timm`, `torchvision`) | `torch.jit.save` the instance beside `plan.py`; the generated `__init__` does `torch.jit.load` and assigns the result as a **plain submodule**, with no type annotation. Scripting the plan *instance* infers the concrete type. |

Pretrained weights are serialized by `torch.jit.save`, and `init` returning the
same values means round 1 preserves them.

**Seam verified** (torch 2.11.0, probe against `nn.Sequential` and a nested
`ModuleList`). What the probe established:

- A reloaded `RecursiveScriptModule` held as a plain submodule **scripts**, and its
  `forward` runs. No `@torch.jit.interface` is required.
- **An interface actively breaks the design.** Annotating the attribute
  `net: ModuleInterface` compiles `forward` but makes parameter access fail with
  `'__torch__.ModuleInterface' object has no attribute or method '0'` — interface
  typing erases everything but the declared methods. Interface-typed `forward` and
  generated parameter paths are **mutually exclusive**, so the interface is dropped
  (§10).
- Generated `getattr` paths script and round-trip: `dump` returned the pretrained
  value and `load` overwrote it. Nested chains work —
  `getattr(getattr(self.net, "layer1"), "0").conv1.weight`, and a dotted tail after
  a `getattr` head is fine.
- Subscripting fails in TorchScript too, with a clearer message than the eager
  `NotImplementedError`: *"Only ModuleList, Sequential, ModuleDict, ParameterList,
  and ParameterDict modules are subscriptable"* — the reloaded type is not the real
  `nn.Sequential`, so `getattr` is mandatory, as assumed.
- `inspect.signature(type(nn.Sequential(...)).forward)` is `(self, input)`, as
  assumed — now only relevant to §5.3's call-site rendering, not to any interface.

### 5.3 Injection rules

- `module` is passed **at the generated call site**, never declared on the
  generated method. The agent builds `source_args` positionally from
  `dataset_names`, so an extra parameter on the *method* fails remotely with
  `source() is missing value for argument ...`.
- A tokenizer must live as `self.<attr>` on the user's module for the
  `torch.classes.ifed.Tokenizer` custom-class swap to fire; it is then baked into
  `model.pt` via `def_pickle`. Reaching it as `module.tok` inside `source` is the
  supported route.
- Multi-dataset `source` parameters are emitted on the generated method in
  **alphabetical Dataset-class order**, with the user's order restored at the call
  site. See §8 for why.
- **Every parameter path is emitted as its own statement.** TorchScript requires
  `getattr`'s second argument to be a string literal — a loop over collected names
  fails with *"getattr's second argument must be a string literal"* — and
  `named_parameters()` is not available at all (*"Module 'Sequential' has no
  attribute 'named_parameters'"*). So `load`/`dump` cannot iterate; the generator
  must fully unroll them, one line per tensor. Both verified on torch 2.11.0.
- Generated `load` must wrap its copies in `with torch.no_grad():`, or the in-place
  write fails at runtime with *"a leaf Variable that requires grad is being used in
  an in-place operation"*. Scripting succeeds either way, so this only shows up when
  the iteration runs.

---

### 5.4 Flat settings must reassemble into `FederateConfig`

The generated plan is the class form (§5.1), so every flat kwarg from D16 has to map
back onto `FederatedModel.__init__`. The mapping is total in both directions — if it
were not, the flat form would be able to express tasks the compiler cannot build:

| `new_task(...)` kwarg | reassembled into |
|---|---|
| `eval_frac=0` | `Flow.Train(...)` with no `evaluate` block |
| `0 < eval_frac < 1` | `Flow.Train(evaluate=TrainEvaluate(eval_stage, eval_frac))` |
| `eval_frac=1` | `Flow.Evaluate()` — no other training kwarg applies |
| `optimizer=` | `Flow.Train.optimizer` (`None` = FedSGD) |
| `local_epochs=` | `Flow.Train.local_epochs` |
| `shuffle=` | `Flow.Train.shuffle` |
| `eval_stage=` | `TrainEvaluate.stage` (only when `0 < eval_frac < 1`) |
| `batch_size=` | `FederatedModel.__init__(batch_size=)` |

D13 is a generation-time *check*, not a defaulting rule: the generator can see whether
the model declared `metrics=`/`evaluate=`, so it rejects `eval_frac > 0` without them
instead of emitting a plan that would collect nothing.

The remaining `new_task` kwargs — `population`, `version`, `cardinality`,
`assign_separation`, `requires` (D14) — are not model settings at all. They were
`task.yaml`, and become the `FederatedTask` / `ComputationPolicy` sent to the driver.
`datasets` are inferred from `source` (D15); only an availability override reaches the
scope, and it feeds the same policy.

`eval_frac` carries the discriminator (D17), so nothing else has to. Note that
`eval_frac=1` maps to `Flow.Evaluate()` rather than to `Flow.Train` with
`dataset_frac=1.0` — those are not the same thing. The training loop computes
`train_records = std::max(1, num_records * (1 - dataset_frac))`
(`training_loop.cpp:202-203`), so a fraction of 1.0 still trains on one record;
evaluation-only is a genuinely different flow. The `0`/`1` sentinels are safe because
`dataset_frac` is validated strictly inside `(0, 1)` at both layers, so neither value
can ever be a legitimate fraction.

Two constraints the generator must carry over, since nothing else will check them:
`optimizer=None` requires `local_epochs == 1` (`config.py:195`), and `eval_stage`
must be a bitmask in `1..7` (`config.cpp:69`).

## 6. Task layer

### 6.1 One scope protocol

`ifed.FederatedTaskScope(server=...)` and `ifed.LocalTaskScope(datasets=...)`
implement the same protocol, so play/real is a one-line swap. There is no
`ifed.compose` namespace and no factory type.

The scope is the **cohort** (D19): `population`, `version`, `cardinality`,
`assign_separation`, `requires`. `new_task` is then purely the computation. Only
`cardinality` is shared with `LocalTaskScope`, where it is `len(datasets)` rather than
an argument (D18) — keeping it on `new_task` would let a local scope be asked for more
agents than it was given data for.

`LocalTaskScope` takes **`datasets=`** because in-process play has no agents, so the
client supplies the rows. `FederatedTaskScope` normally takes nothing: which datasets
the task needs is inferred from `source` (D15), matching what `TaskRunCmd` already does
when `task.yaml` omits its `datasets:` block. A non-default availability policy
(`min_count`, `slice`, `version`) is the only thing that has to be stated, and it goes
on the scope for the same reason — it describes the data landscape, not one task.

Local datasets should reuse the `ifed2` vocabulary — `InlineRecords`, `LocalData`,
`UrlData`, and `AgentGroup(..., split=True)` — covering inline dicts, many parquet
files, and splitting one file across agents.

> A stronger alternative worth considering: make the local scope yield an
> **endpoint** and keep exactly one client type, as `ifed2`'s `Simulation` does.
> Parity then holds structurally instead of by discipline.

### 6.2 Compile caching

`new_task` compiles. The result is cached on the plan plus the structural bits of the
training settings (§3.4), so N tasks from one plan compile once. Under D19 a cohort is
a scope, so this cache must sit **above** the scope — cached per scope, N cohorts would
mean N identical compiles. Local compile failures and remote rejections must raise **distinct exception
types** — otherwise a `torch.jit.script` error and an unmatched population are
indistinguishable at the call site.

### 6.3 Scope exit stops tasks (D10)

```python
def __exit__(self, exc_type, exc, tb) -> bool:
  for task in reversed(self._tasks):
    try:
      task.stop(force=False)          # POST /driver/v1/tasks/{id}:cancel
    except Exception as e:
      log.warning("failed to stop task %s: %s", task.id, e)
  return False                        # never swallow the body's exception
```

Requirements: best-effort (one failure must not block the rest), never mask an
in-flight exception, `force=False` by default, and `stop()` idempotent — a second
call on a terminal task is a no-op, since cancellation is irreversible and
iteration numbers are never reused.

**Accepted trade-off:** no resume across processes. A hard kill skips `__exit__`
entirely, so tasks still leak in the case that matters most — which argues for a
driver-side per-iteration deadline (§8) rather than anything client-side. If
detaching is later wanted, `new_task(..., stop_on_exit=False)` is additive.

---

## 7. HTTP contract used

From `driver/api/http/src/main/kotlin/Types.kt:57-82`:

```kotlin
data class FederatedIterationSpec(
  val afterIteration: Long,          // compare-and-set; 0 creates iteration 1
  val sourceState: ArtifactReference? = null,   // null = continue from iteration afterIteration
  val cardinality: Int? = null,
)

data class FederatedIterationStatus(
  val iterationNumber: Long,
  val storage: ArtifactStorageSpec,
  val sourceChecksum: String,        // "" until the workflow records the iteration
  val targetState: ArtifactReference? = null,   // set iff completed; signed for download, NOT a sourceState
  val error: String? = null,
)
```

`iterate_next` maps to: `POST /driver/v1/tasks/{id}/iterations` with
`afterIteration = n-1` and **no `sourceState`** — the server continues from the state
iteration `n-1` produced, so the SDK threads nothing. `targetState` is a signed
download locator: fetch bytes with it, never submit it. Only a state the SDK modified
locally needs an explicit `sourceState`, obtained from `GET /driver/v1/uploads`. There is **no per-iteration metrics channel** — which is why
metrics ride inside `ServerState` (D5/D8) rather than being returned by the driver.

See [client-driven tasks](client-driven-tasks.md) for the full contract, and
[`examples/pytorch-functional`](../../examples/pytorch-functional) for this API
written out against a real computation (a non-runnable preview, deliberately the
same task as `examples/pytorch-iris-classification`).

---

## 8. Platform work and known bugs

Ordered by whether this design is blocked on them.

**Was blocking, now fixed**

1. **GCS signed-path rejection.** `DriverCore.sign` returns `targetState` through
   `storage.readAccess`; `GcsBucket` returns `uri.rawPath + "?" + rawQuery`, which
   begins with `/`, and `DriverService.validateIteration` rejects any
   `sourceState.path` starting with `/`. `FileStorage` and `HttpStorage` define
   `readAccess` as identity, so it never appeared locally — the state-threading loop
   the docs prescribed was a hard 400 on stgn/prod and green everywhere else.
   Fixed by making `sourceState` **optional**: omitted, the server continues from its
   own `IterationRecord`, which holds the storage-relative path, so no path crosses
   the wire. The route guard is unchanged. **The SDK must omit `sourceState` to
   continue; `targetState` is download-only and submitting it still 400s.** Supplying
   `sourceState` remains the path for a locally modified state, via `GET /driver/v1/uploads`.

**Correctness, reachable through this API**

2. **Metrics accumulators.** Mean-of-means in `aggregate_metrics`' `_avg`
   (`metrics.py:430-432`) plus `track_avg`'s sum-of-batch-means yields fractional
   counts; `_stage_prefix` returns `""` for stage 0 (`metrics.py:27-36`), which is
   what an eval-only run passes, so `_prefixes_with` and `_weight_n_base` silently
   find nothing; user keys can collide with generated prefixed/suffixed ones.
3. **BatchNorm buffers are not federated.** `dump_params` ships trainable
   parameters only, so a pretrained backbone's `running_mean`/`running_var` diverge
   per agent and are never averaged. Invisible to a user who never writes
   `load`/`dump`. Recommendation: federate float buffers in `Flow.Train`, skip them
   in `Evaluate`/`Collect`.
4. **Multi-dataset misbinding.** `config.cpp:19` declares a key-sorting
   `nlohmann::json` and `:96-104` re-derives `dataset_names` alphabetically, while
   `training_loop.cpp` consumes them positionally. Generated plans dodge this via
   alphabetical emission (§5.3), but hand-written plans misbind — **silently** when
   two datasets share a field name of the same type.
5. **`erased_params` is file-global, keyed by parameter name**
   (`rewriter.py:586-590`), so `x.shape` is rewritten to `x["shape"]` if any
   unrelated method has a dataclass parameter named `x` with a `shape` field.

**Enabling**

6. **`FederatedIterationSpec.deadlineSeconds`** plus a driver-side timer that fails
   the iteration with a real `error`. Without it, a bad checksum, an unsatisfiable
   cardinality and a merely slow fleet are indistinguishable, and every client
   reimplements the same racy poll-then-cancel.
7. **Echo the accepted `sourceChecksum` immediately** instead of `""` until the
   workflow records the iteration.
8. **Reserve `init`** as a helper name in the generator, and keep all generated
   imports function-local (§3.6).

---

## 9. Open items

- ~~Prototype the instance-mode module seam first (§5.2).~~ **Done** — the seam
  works, but only without the `@torch.jit.interface` the design had specified; see
  §5.2. Probed on torch 2.11.0 with `nn.Sequential` and a nested `ModuleList`.
  Two things the probe did **not** cover, and which are now the gating unknowns:
  (a) a real `timm` resnet18 rather than a toy module — `scriptable=True` is claimed
  to work but is unverified here, and `timm` must also be in the executor package
  catalog for a task to use it at all;
  (b) the same plan driven through the real `ifed_compiler` pipeline rather than a
  direct `torch.jit.script`, since the compiler transpiles *source* (§3.1) and
  symlinks non-`.py` files — the `module.pt` side artifact depends on that loop.
- `batch_size` is placed with `flow` at `new_task` here, since both are
  `FederateConfig` fields resolved from `config.json` at runtime. The original
  sketch had it on `FunctionalModel`. **Confirm.**
- Whether to fix the metrics accumulators (§8.2) or bypass them for the functional
  path. D5 assumes fixing.
- No hyperparameter channel in v1: TorchScript rejects a module-level global scalar
  referenced from a free function, so per-round scalars must be literals or ride in
  `state`.
- `ifed.FunctionalModel` ships inside the `ifed-sdk` distribution, since `ifed` is a
  regular package and no sibling distribution can contribute to it. That means it is
  installed into the executor image and per-task venvs, so its module scope must
  stay import-light.

---

## 10. Rejected alternatives

- **A wrapper/Trainer facade** (`ifed.federate(model=, loss=, optimizer=)`). Must
  synthesize `forward` from field names, which cannot express images (hands a
  conv2d a flat vector) or text (the tokenizer needs the module) — it breaks on
  exactly the models the sugar targets, and relocates TorchScript errors into
  generated source.
- **`features=`/`target=` field lists.** Reverts D2.
- **`ifed.dataset(...)` factory, and `Batch`/`Params`/`Scalars` type aliases.** New
  vocabulary for no capability; §3.2 makes the schema class irreducible anyway.
- **A separate metric vocabulary** (`score`/`bins`/`report`). Cleaner than the
  accumulators and avoids §8.2 outright, but contradicts D5's reuse principle.
  Revisit if fixing the accumulators proves expensive.
- **Deriving mode from callback presence** instead of `flow=`. Loses
  `Flow.Evaluate`/`Collect` for free and adds a second way to say the same thing.
- **`params=` as a shape/dtype template.** `ifed2`'s `functional.py:234-238` emits
  `nn.Parameter(torch.zeros(shape))`, discarding the caller's values — for any
  nonlinear net that is a dead network (`relu(0·x+0) = 0` zeroes every gradient),
  with no error. `module=`/state carries **values**.
- **`torch.jit.save` as the module transport in class mode.** Unnecessary when
  source is available, and the reloaded `RecursiveScriptModule` is not subscriptable.
- **`@torch.jit.interface` for the instance mode.** Was the specified mechanism
  until the §5.2 probe showed it is not merely unnecessary but disqualifying:
  interface typing exposes only the declared methods, so `forward` compiles while
  every generated parameter path fails with `'__torch__.ModuleInterface' object has
  no attribute or method '0'`. A plain, unannotated submodule gives both.
- **Decorator registry** (`@ifed.loss`, `@ifed.source`). Makes the authoring file
  the compiled plan, which `extract_server` copies verbatim into the executor —
  giving `ModuleNotFoundError` for the user's own imports inside every server phase.
- **Cloudpickling server callbacks by value** (`ifed2`'s approach). Unnecessary
  here: §3.3 splicing achieves the same with no platform change.
