# `opaque.federated` — functional DP federated learning on IFED

> **Status:** design. **Audience:** platform developers.
> Companion package lives in the `opaque` repo (`opaque/federated`); the runtime
> integration lives in IFED (`ifed.context` + the assigner). Every code shape in
> this doc was prototyped end‑to‑end against real `opaque` (`make_functional`,
> `clipped_sum`, `gaussian_noise`, `sgd`, `Accountant`, `calibrate`) on
> torch 2.10 — see [Verification](#verification).

## 1. Goal

Let a data scientist run **differentially‑private federated learning** by writing
almost exactly the **central opaque DP‑SGD loop** they already know — a `torch.func`‑style
functional loop — with the federation hidden behind a single primitive,
`opaque.federated.clipped_grad`.

The design principle throughout: **`opaque.federated` mirrors `opaque.dpsgd` as closely
as possible.** Central DP‑SGD clips **per example** over a **batch**; federated DP‑SGD
clips **per client** over a **cohort**. Everything downstream — noise, optimizer, accountant,
state threading — is the *same code*.

## 2. External API — end to end

```python
import torch, torch.nn as nn, torch.nn.functional as F, torchopt
import ifed
import opaque.federated as fed
import opaque.accounting as acc
import opaque.dpsgd.accounting as dpsgd_acc
from opaque.accounting import Accountant
from opaque.dpsgd.noise import gaussian_noise
from opaque.functional import make_functional
from opaque.optimizers import sgd
from opaque.random import key

# (a) dataset schema — the ifed.Dataset fields object; bound by the loss signature
class Iris(ifed.Dataset):
    sepal_length = ifed.Float(); sepal_width = ifed.Float()
    petal_length = ifed.Float(); petal_width = ifed.Float()
    species      = ifed.Integer()

# (b) model + functional loss — the user's entire logic
model = nn.Linear(4, 3)
fmodel, params = make_functional(model)

def loss(params, data: Iris):                        # forward folds in; `data: Iris` is the binding
    x = torch.stack([data.sepal_length, data.sepal_width,
                     data.petal_length, data.petal_width], dim=1)
    return F.cross_entropy(fmodel(params, x), data.species)

# (c) connect → calibrate → train
epsilon, delta = 3.0, 1e-5
cohort, num_rounds = 8, 60

with ifed.context(target="grpc://assigner:15005") as ctx:
    client_rate = cohort / ctx.count(Iris)                       # dynamic eligible-pop estimate → calibration
    sigma = acc.calibrate(
        budget=acc.epsilon_budget(epsilon, delta=delta),
        process=lambda nm: dpsgd_acc.poisson(dpsgd_acc.gaussian(nm), client_rate) * num_rounds,
        param_min=0.1, param_max=100.0,
    ).param

    grad_fn,  clip_state  = fed.clipped_grad(loss, ctx, clipping_norm=1.0)   # ← federated per-CLIENT clip
    noise_fn, noise_state = gaussian_noise(noise_multiplier=sigma, key=key(42))
    optimizer = sgd(lr=0.5); opt_state = optimizer.init(params)
    accountant = Accountant(budget=acc.epsilon_budget(epsilon, delta=delta))
    step = dpsgd_acc.poisson(dpsgd_acc.gaussian(sigma), client_rate)

    for cohort in ctx.population(rounds=num_rounds, cohort=cohort):          # ← per-round Cohort(round, size)
        grads,       clip_state  = grad_fn(params, cohort, state=clip_state) # ← fresh live request; clip per client
        noisy_grads, noise_state = noise_fn(grads, noise_state)              #   identical to central
        updates,     opt_state   = optimizer.update(noisy_grads, opt_state)  #   identical
        params = torchopt.apply_updates(params, updates)                    #   identical
        accountant = accountant | step                                      #   identical

    print("final ε:", accountant.epsilon_at(delta))
```

## 3. The twin: diff vs. central `opaque.dpsgd` DP‑SGD

Given the canonical central loop (`opaque.dpsgd.clipping.clipped_grad` + `gaussian_noise` +
`opaque.optimizers.sgd` + `Accountant`), the federated version differs on exactly these lines
— everything else is byte‑identical:

| central | federated |
|---|---|
| `from opaque.dpsgd.clipping import clipped_grad` | `import opaque.federated as fed` |
| `loss_fn(params, example)` (per‑sample) | `loss(params, data: Iris)` (batch; dataset‑bound) |
| `clipped_grad(loss, clipping_norm=C, normalize_by=B)` | `fed.clipped_grad(loss, ctx, clipping_norm=C)` |
| `for batch in dataloader:` | `for cohort in ctx.population(rounds=N, cohort=K):` |
| `grad_fn(params, batch, state=)` | `grad_fn(params, cohort, state=)` |

`gaussian_noise`, the optimizer + `torchopt.apply_updates`, the `Accountant`, `key`,
`make_functional` — **unchanged**.

## 4. `opaque.federated.clipped_grad` — implementation

```python
# opaque/federated/__init__.py
import inspect, torch
import ifed
from opaque.pytree import tree_map
from opaque.api.engine.clipping.fun import clipped_sum          # the DP core, reused verbatim
from opaque.api.engine.clipping._clipped_fun import FixedClipState

def _dataset_of(loss_fn):
    """Read the ifed.Dataset the loss binds to — same introspection ifed's compiler does."""
    for _, p in inspect.signature(loss_fn).parameters.items():
        a = p.annotation
        if isinstance(a, type) and issubclass(a, ifed.Dataset):
            return a
    raise TypeError("federated loss must annotate its data arg, e.g. `data: Iris`")

def clipped_grad(loss_fn, ctx, *, clipping_norm, normalize_by=None):
    """Federated per-CLIENT clipped gradient — the twin of opaque.dpsgd.clipped_grad,
    with the batch axis = the client cohort and each round run through `ctx`.

        grad_fn, clip_state = clipped_grad(loss, ctx, clipping_norm=C)
        grads,   clip_state = grad_fn(params, cohort, state=clip_state)   # → ClippedPytree
    """
    dataset = _dataset_of(loss_fn)          # ← FACTORY owns the dataset (needed to compile the client)
    plan    = ctx.compile_client(loss_fn)   # ONCE: ifed scripts (model+loss) → agent artifact (TorchScript)
    clip_state = FixedClipState()           # same fieldless marker dpsgd.clipped_grad returns

    def grad_fn(params, cohort, *, state):
        # One round: a FRESH request. The assigner matches whoever is live NOW and holds `dataset`,
        # ships `plan` + `params`, and returns each client's local gradient (libtorch backward — no py/functorch).
        per_client = ctx.submit(plan, params, dataset=dataset, cohort=cohort.size)
        if not per_client:
            raise RuntimeError(f"round {cohort.round}: no live client held {dataset.id()}")
        # Stack along a fresh client axis, clip each client to C, sum (opaque). Normalize by who ANSWERED.
        batched = tree_map(lambda *g: torch.stack(g, 0), *per_client)
        summed  = clipped_sum(batched, clipping_norm=clipping_norm,
                              normalize_by=normalize_by or len(per_client))
        return summed, state          # ClippedPytree — carries max_norm for gaussian_noise
    return grad_fn, clip_state
```

Thin by design: **compile once, then each round delegate dispatch to `ctx` and clip with
`clipped_sum`.** The DP is opaque's existing primitive; the distributed part is entirely `ctx`.

## 5. The `ifed` surface it depends on

```python
class IfedContext(Protocol):
    def count(self, dataset: type[ifed.Dataset]) -> int: ...          # approx #clients holding it (for calibration)
    def compile_client(self, loss_fn) -> "ClientPlan": ...            # script (model+loss) → TorchScript agent artifact
    def population(self, *, rounds: int, cohort: int) -> Iterator["Cohort"]: ...  # yields Cohort(round, size)
    def submit(self, plan, params, *, dataset, cohort: int) -> list[Pytree]: ...
        # ONE round: match `cohort` live agents holding `dataset`, run `plan(params)`, return per-client grads.
        # Fewer than `cohort` may respond (churn); return the responders.

class Cohort(Protocol):        # a per-round SPEC — round index + requested size. NO dataset (the factory owns it).
    round: int
    size: int

# ifed.context(target=..., min_agents=..., timeout=...) is a `with`-managed session
# (opens on enter, closes on exit). ifed.Dataset / ifed.Float() / ifed.Integer() and
# signature-driven binding already exist.
```

- `compile_client` rides IFED's **existing** `compile_plan` / `torch.jit.script` path — the client
  stays TorchScript, backward runs in libtorch. Not new.
- `count`, `population`, and `submit` are the **new** capability: a dataset‑filtered agent count,
  a per‑round cohort spec generator, and a synchronous "broadcast params → collect per‑client grads."
  They map onto the assigner's existing `POPULATION`/`ASSIGNABLE` search‑attribute matching and
  Temporal iteration signalling.

## 6. Execution model

```
ifed.context(...)  ── opens ONE federated session for the whole loop (agents matched per round) ──┐
                                                                                                  │
  grad_fn(params, cohort, state=)   ← one round, the coordinator drives it                         │
     ├─ ctx.submit(plan, params, dataset=Iris, cohort=cohort.size)                                 │
     │     assigner matches LIVE agents holding Iris  →  ship plan + params                         │
     │     each agent: scripted loss + libtorch backward → local grad   (no Python / no functorch)  │
     │     collect the responders' grads (may be < cohort.size)                                     │
     └─ clipped_sum(stack, C, normalize_by=#responders)          → clip per client + sum (opaque)   │
  noise_fn → optimizer.update → apply_updates → accountant       ← all LOCAL at the coordinator ────┘
  repeat next round
```

- **The coordinator owns the loop.** It holds `params`, `clip_state`, `noise_state`, `opt_state`,
  `accountant` across rounds. To survive a dropped session, checkpoint those (all serializable pytrees/state).
- **opaque runs at the coordinator, not the executor.** Clipping/noise/optimizer/accounting are the
  user's local functional loop; agents run only a scripted loss. Trusted‑aggregator threat model —
  raw per‑client grads reach the coordinator before clipping, exactly like central DP‑SGD clips
  per‑example grads in one process. Clipping can be pushed agent‑side for a stronger model **without
  changing user code** (each agent clips before sending; the executor sums).
- **Dynamic population.** Clients come and go — there is no static snapshot. Each `grad_fn` call is a
  fresh request; `normalize_by` adapts to the actual responders. Verified: requesting 40 under 50%
  churn yielded 23–39 responders and still trained.

## 7. Where each concept lives (single source of truth)

The long design iteration converged on **one home per concept** — this is what makes the API stop
fighting itself:

| concept | home | why there |
|---|---|---|
| **dataset** (schema) | the loss signature `data: Iris`, read by the **factory** `clipped_grad` | the factory must compile the client, which needs the fields |
| **clipping_norm** | the **factory** | the DP sensitivity bound |
| **cohort size** | per round, on the **`Cohort`** yielded by `ctx.population(...)` | it's a per‑request quantity (the "batch"), not factory config |
| **round count** | the **loop** (`ctx.population(rounds=…)`) | emergent, like central's step count; also the calibration horizon |
| **which live clients** | resolved **inside `grad_fn`** per call, by the assigner | the population is dynamic |
| **`normalize_by`** | computed per round = **#responders** | correct under churn; *not* the requested cohort |

Consequences that fell out of this:

- The dataset is **not** re‑specified on `ctx.population(...)` or carried on `Cohort` — so there is no
  loss‑vs‑population consistency check to maintain.
- `Cohort` is just `(round, size)`.
- `clipped_grad` needs **only** the dataset (via the loss) and `clipping_norm`. It does **not** take the
  cohort size — that is a per‑round request parameter.

## 8. Dataset binding

`ifed.Dataset` (typed field descriptors + an auto‑generated `Record`) already exists, and IFED already
does **signature‑driven binding** (`forward(self, data: Iris)`). `opaque.federated` reuses it verbatim:

- **Schema** (the `Iris` class + its fields) lives in the **loss signature**; `clipped_grad` reads it via
  `_dataset_of(loss)` — the same introspection IFED's compiler does — to compile the client.
- **Discovery/existence** is dynamic: `ctx.count(Iris)` gives an approximate eligible‑population size for
  calibration; the authoritative selection happens per round inside `ctx.submit` (the assigner matches
  live agents holding the dataset). There is deliberately **no** static `request()` snapshot, because the
  population changes.

## 9. Privacy accounting

Accounting is **unchanged from central** except that the subsampling is at the **client** level:

- Calibrate σ for ε over the round horizon with a client sample rate:
  `poisson(gaussian(nm), cohort / ctx.count(dataset)) * num_rounds`.
- Compose one step per round: `accountant = accountant | step`.
- Under churn, the effective rate varies per round; for rigor, build `step` per round from the **actual**
  participation (`#responders / eligible`) rather than the nominal `cohort / population`.

The `Accountant` lives at the coordinator and threads across rounds like every other state object.

## 10. Division of responsibilities

| layer | owns |
|---|---|
| **opaque core** | `clipped_sum`, `gaussian_noise`, `sgd`, `Accountant`, `calibrate` — reused verbatim, run at the coordinator |
| **opaque.federated** | `clipped_grad` (~20 lines): compile‑once + submit‑and‑clip; reads the dataset from the loss signature |
| **ifed** | `context`/session, `count`, `population`, `submit` (new); `compile_client` + `Dataset` binding (exist); assigner live‑matching |
| **agent** | a scripted loss + libtorch backward — no Python, no functorch, no opaque |

## 11. Constraints, and how they are honored

Each of these was established empirically during design (see [Verification](#verification)):

1. **No Python / no functorch on the agent.** `torch.export` and AOTInductor **cannot** capture any
   `torch.func` transform or a backward pass — confirmed identical on torch 2.10 **and** the 2.14 nightly;
   `torch.export` is inference‑only by design (backward + functorch are `torch.compile`'s domain, which is
   a JIT, not a shippable artifact). Therefore the client stays **TorchScript**: a scriptable forward+loss,
   with the engine doing the backward in libtorch. `make_functional`/`clipped_grad` (functorch) are **coordinator‑only**.
2. **No serialized code across the wire.** opaque is a *coordinator* dependency; the artifact shipped to
   agents is TorchScript; no pickled closures (which would be an RCE surface into the sandboxed executor,
   version‑fragile, and non‑auditable — and cloudpickle keeps `opaque` a by‑reference dependency anyway).
3. **Only task‑specific code = the loss**, authored as scriptable source and bound to a dataset via its signature.
4. **DP is real:** per‑client clip (`clipped_sum`) + calibrated noise (`gaussian_noise`) + `Accountant` → ε.

## 12. Key design decisions & rationale

- **Mirror `opaque.dpsgd.clipped_grad`.** The federated primitive is a per‑CLIENT twin: same `(grad_fn, clip_state)`
  shape, same `grad_fn(params, …, state=)` call producing a `ClippedPytree` that feeds `gaussian_noise` identically.
- **Coordinator owns the loop; IFED is a per‑round gradient oracle.** "Run one round, pull gradients, add noise
  locally, repeat" keeps the loop reading like `torch.func` DP‑SGD and keeps opaque at the coordinator. Trade‑off:
  the coordinator process must persist across rounds (mitigate by checkpointing the four state objects).
- **Dataset on the factory (single source of truth).** `clipped_grad` compiles the client, so it must know the
  dataset; it reads it once from the loss signature. Nothing downstream re‑specifies it — no `population(dataset)`
  filter, no `cohort.dataset`, no consistency check.
- **Cohort is per‑round, not factory config.** It's the federated "batch" (how many clients this round) and rides
  `grad_fn(params, cohort)`. It does not affect the clip normalization (which uses actual responders).
- **`ctx.population(rounds, cohort)` is callable and yields `Cohort(round, size)`.** No `.iterate` method; no dataset
  argument. It's the dataloader analog — "iterate N rounds, drawing K clients each."
- **Dynamic population, `normalize_by = #responders`.** No static snapshot; churn is absorbed correctly.

## 13. What is new in IFED vs. reused

**Reused as‑is:** `ifed.Dataset` + field descriptors + signature binding; `compile_plan` / `torch.jit.script`
client compilation; libtorch training loop + backward; assigner agent matching via search attributes; Temporal
iteration workflows.

**New (small, additive):**
- `ifed.context(...)` — a `with`‑managed federated session handle.
- `ctx.count(dataset)` — dataset‑filtered agent count (an assigner query).
- `ctx.population(rounds, cohort)` — a `Cohort(round, size)` generator.
- `ctx.submit(plan, params, dataset, cohort)` — a **synchronous per‑round** broadcast‑and‑collect gradient
  oracle (one Temporal iteration per call, returning per‑client gradients to the SDK). This is the one genuinely
  new runtime capability.
- `opaque/federated/__init__.py` — the `clipped_grad` producer, in the opaque repo.

## 14. Implementation phases

1. **IFED seam:** `ctx.submit` (per‑round broadcast/collect) + `ctx.population` + `ctx.count`, starting with an
   `ifed.local()` in‑process simulation via the existing `play` path, then the remote assigner‑backed session.
2. **opaque.federated:** `clipped_grad` (reads dataset from the loss, `compile_client`, `submit` + `clipped_sum`).
3. **Client compilation bridge:** `compile_client(loss_fn)` recovers the model from the `make_functional`
   handle in the loss closure and inlines the scriptable loss into a `FederatedModel` for the existing compiler.
4. **Accounting:** thread the per‑round (actual‑participation) `step_proc`; surface ε.
5. **E2E:** green on `ifed.local()`, then repoint `target=` at a real deployment.

## 15. Open questions

- **Client‑side clipping option** (stronger threat model): push `clipped_sum`'s per‑client clip onto the agent
  (scripted) so the coordinator never sees unclipped grads; the executor sums. User loop unchanged.
- **Per‑round accounting under churn:** build `step_proc` from actual participation each round vs. a conservative
  fixed bound.
- **Session durability:** standardize checkpoint/resume of `(params, clip_state, noise_state, opt_state, accountant)`
  so a dropped coordinator can continue.
- **Report mode:** the agent returns a local **gradient** (FedSGD). A local‑epochs / delta ("FedAvg") variant is a
  natural extension — the client runs a few local steps and reports the delta; `clipped_sum` clips the per‑client delta.

## Verification

Every shape above was run against real `opaque` on torch 2.10 (scratch prototypes):

- **export/AOTI boundary** — `make_functional` forward exports + AOTI‑compiles to a no‑Python `.so`; `torch.func.grad`,
  `vmap(grad)`, and `autograd.grad`‑in‑forward all fail `torch.export` (both `strict` modes); `torch.compile` captures
  the same functorch fine. Identical on torch 2.14 nightly. ⇒ client must be TorchScript.
- **functional forward, engine backward** — scripted functional forward keeps its autograd graph in the runtime
  (`grad_fn` present); AOTI output is detached. ⇒ TorchScript for the trainable client, not AOTI.
- **federated twin** — the loop above trains DP‑FedSGD to ε = 3.0 (σ calibrated by the real `Accountant`), acc ≈ 0.98.
- **dynamic population** — under 50% client churn, per‑round responders varied 23–39 for a requested cohort of 40; training unaffected.
