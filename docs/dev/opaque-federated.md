# `opaque.federated` — functional DP federated learning on IFED

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / opaque.federated

> **Status:** implemented (companion package `opaque-federated` in the `opaque`
> repo). **Audience:** platform developers.

## 1. Goal

Let a data scientist run **differentially-private federated learning** by
writing almost exactly the **central opaque DP-SGD loop** they already know —
sample a batch, take a clipped gradient, add noise, step the optimizer, account
— with federation hidden behind federated twins of the loop's data primitives.

The design principle: **every central primitive has a federated twin with the
same shape**, and the twins differ from the originals only where federation is
genuinely different:

| central | federated | what changes |
|---|---|---|
| `Dataset` (examples) | `opaque.federated.Population(name)` | a symbolic pool of clients owned by Opaque |
| `Sampler` (yields index lists) | `opaque.federated.MinSepSampler(population, batch_size, bands)` | yields Opaque `Cohort` *specs*; selection is enforced by the platform, not enumerated by the sampler |
| `batch` (tensors) | `opaque.federated.Cohort(round, size, …)` | **symbolic**: per-client gradients depend on the params, so the batch cannot exist before execution |
| `DataLoader` | `opaque.federated.DataLoader(population, batch_sampler=…, rounds=N)` | owns the round horizon |
| `clipped_grad` (per-example) | `opaque.federated.clipped_grad(loss_fn, client, clipping_norm=, params=)` | clips per **client** over a cohort; executes one federated iteration per call |

Everything downstream — `gaussian_noise`, the optimizer + `torchopt.apply_updates`,
the `Accountant` — is **unchanged central opaque**, running in the researcher's
process.

## 2. External API — end to end

```python
import torch, torchopt
import ifed
import opaque.federated as fed
from opaque.dpsgd.noise import gaussian_noise
from opaque.optimizers import sgd
from opaque.random import key

class Iris(ifed.Dataset):
    sepal_length = ifed.Float(); sepal_width = ifed.Float()

def loss_fn(params, data):                          # functional loss, explicit params
    pred = data["sepal_length"].unsqueeze(1) @ params["w"] + params["b"]
    return ((pred.squeeze(-1) - data["sepal_width"]) ** 2).mean()

params = {"w": torch.zeros(1, 1), "b": torch.zeros(1)}

population = fed.Population(name="/hive")
sampler    = fed.MinSepSampler(population, batch_size=8, bands=4)
loader     = fed.DataLoader(population, batch_sampler=sampler, rounds=60)

with ifed.Client(server="http://host:15004") as client:   # or ifed.Simulation(...).client()
    grad_fn, clip_state   = fed.clipped_grad(loss_fn, client, clipping_norm=1.0,
                                             params=params, data=Iris)
    noise_fn, noise_state = gaussian_noise(noise_multiplier=sigma, key=key(42))
    optimizer = sgd(lr=0.5); opt_state = optimizer.init(params)

    for cohort in loader:                                              # ← Cohort(round, size)
        grads,  clip_state  = grad_fn(params, cohort, state=clip_state)  # ← one federated iteration
        noisy,  noise_state = noise_fn(grads, noise_state)               #   identical to central
        updates, opt_state  = optimizer.update(noisy, opt_state)         #   identical
        params = torchopt.apply_updates(params, updates)                 #   identical
```

## 3. Execution model: one factory = one task, one call = one iteration

`clipped_grad` **compiles once and creates ONE interactive `FederatedTask`**; each
`grad_fn(params, cohort, state=)` application drives **one iteration** of it:

```
fed.clipped_grad(loss, client, …)                 # compile artifacts (eager)
   └── first grad_fn call: client.create_task(ifed.Task(...))
         → ONE interactive FederatedTask (iterationCount = loader.rounds)

grad_fn(params, cohort, state=)                   # per round
   └── run.iterate(ifed.ModelState(params)).result()
         → POST /driver/v1/tasks/{id}/rounds      (params become the iteration's sourceState)
         → prepare → collect exactly k agents → aggregate (per-client clip) → finalize
         → GET /rounds/{i} → download → rebuild ClippedPytree
```

This structure is what makes the sampler honest:

- **Min-separation is enforced by the platform across the whole run.** The
  agent-side check (`TaskHistory.findIteration(taskId)` vs
  `AssignSeparationPolicy.iterationDelta`) is scoped per task id — because all
  rounds share one task, `separation = bands - 1` means an agent that served
  round `r` is ineligible until round `r + bands`. Agent history is persisted
  (`TaskHistoryStorage`), so the guarantee survives agent restarts (the storage
  retention policy must cover the run's duration).
- **Exact-cardinality cohorts.** `FederatedIterationWorkflow` blocks until
  exactly `cardinality` submissions arrive. Cohort size is a guarantee, not
  best-effort — so `normalize_by = k` is a constant and the sensitivity
  `clipping_norm / k` is data-independent. The cost: a round with fewer than
  `k` live eligible agents stalls until the round-input/iteration timeout.
- The coordinator owns the loop and all DP state (`params`, `clip_state`,
  `noise_state`, `opt_state`, accountant) across rounds; IFED is a per-round
  gradient oracle.

**Unbounded loaders.** A `DataLoader` with `rounds=None` (an open-ended participation
schedule) maps to an unbounded interactive IFED task (`iterations=None`); the loop is then
finished explicitly by the researcher (`run.complete()`), rather than counting down a fixed
horizon. `clipped_grad` passes `cohort.rounds` straight through, so `None` flows to the task
unchanged.

The client seam is `ifed.Task → Client.create_task(...) → Run.iterate(state)` — the client
comes from `ifed.Client(server=…)` (or `ifed.Simulation(...).client()` for a local run) — see
[Federated client](federated-client.md).

## 4. Where each concept lives

| concept | home | why |
|---|---|---|
| population (who) | `opaque.federated.Population` — name | Opaque owns its loader/sampler vocabulary and translates the name to a native task population |
| dataset schema | the loss (`data=` / annotation), read at compile | the factory compiles the client, which needs the fields |
| clipping norm | the `clipped_grad` factory | the DP sensitivity bound |
| cohort size, min-separation | the **sampler** (`batch_size`, `bands`) | participation structure is privacy-relevant sampler vocabulary |
| round horizon | the **loader** (`rounds=`) | like central's step count; also sets the task's `iterationCount` |
| per-round spec | `opaque.federated.Cohort` — symbolic batch/config carrier | resolved only by executing the round; loaders stamp `rounds`/`population`/`origin` |
| which agents serve a round | the assigner + agent-side policy checks, per iteration | the population is dynamic |
| noise, optimizer, accounting | central opaque, user-owned | unchanged by design |

`Population`/`Cohort`, `clipped_grad`, samplers, and `DataLoader` are
`opaque.federated` vocabulary. Opaque compiles each cohort onto IFED's native
task values (`Population.cardinality`, `AssignSeparationPolicy`, and data
availability).

## 5. Per-client clipping — the pickled aggregate

The DP core ships as the task's cloudpickled `aggregate` callback and runs
server-side (executor):

```python
def aggregate(states: list[AgentState]) -> RoundResult:   # pickled by value
    # clip each CLIENT's gradient contribution to C, then sum
    # → L2 sensitivity of the result to any one client ≤ C
```

`grad_fn` then rebuilds `opaque.types.clipped(grads / k, max_norm=C / k)` — the
same `ClippedPytree` contract central `clipped_grad` produces, so
`gaussian_noise` calibrates identically. Trusted-aggregator threat model: raw
per-client gradients reach the executor (not the coordinator) before clipping.
Pushing the clip agent-side (stronger model, unchanged user loop) is a
follow-up.

## 6. Sampling honesty and accounting

- **`MinSepSampler` claims only what IFED enforces.** Assignment today is
  greedy first-come among live eligible agents — there is **no randomness
  guarantee** — so the sampler has no `sampling_prob`/`key` and supports only
  **non-amplified** BandMF-style accounting: `min_sep = bands`,
  `max_participations = ceil(rounds / bands)` (see `opaque.dpftrl`). A
  `PoissonSampler` twin (amplification) needs assigner-side randomized
  selection and per-round cardinality — future work.
- **Accounting stays user-owned**, exactly as in central opaque: the sampler
  exposes its participation structure (`bands`, `batch_size`) and the loader
  its `rounds`; the researcher builds the `DpProcess` and threads the
  `Accountant` themselves.

## 7. Failure semantics (v1)

A failed iteration (agents keep aborting, timeouts) fails the interactive task,
which fails the run — `RoundHandle.result()` raises with the task error. Restarting means a
fresh task: separation history does not carry over, so for BandMF-style
accounting restart the schedule conservatively (fresh accountant or a
conservative composition of both runs). Follow-up options, in order of
ambition: client re-submission of a failed round; in-task iteration retry
(subtle: agents that served the failed attempt have recorded history and will
decline the retry — correct for min-sep, but can deadlock small populations).

## 8. Future work

- **Poisson cohort sampler** — assigner-side randomized selection +
  per-round cardinality, enabling amplification
  accounting and `PoissonSampler`/`CyclicPoissonSampler` twins.
- **`len(Population)` / census** — a dataset-filtered agent count for
  calibration (`cohort / N` sample rates).
- **Agent-side clipping** — stronger threat model, same user loop.
- **Per-dataset version pinning** through `dataset_policies` overrides.
- **Session durability** — checkpoint/resume of the coordinator loop state and
  `Run` re-attachment.

## See also

- [Federated client](federated-client.md) — `Client`/`Task`/`Run`, the
  iterative-task seam this design rides on.
- `opaque` repo: `packages/opaque-federated` (the twins) and
  `docs/reference/federated.md` (user-facing reference).
- [examples/opaque-federated-regression](../../examples/opaque-federated-regression/README.md)
  — the end-to-end demo loop.
