---
sessionId: session-260713-202426-2728
---

# Requirements

### Overview & Goals
Deliver an IFED-native, engine-explicit Python client API that compiles a PyTorch plan once, creates a declarative federated task, and drives an interactive task one explicit iteration at a time. It must support Opaque later without making Opaque’s cohort, loader, sampler, or privacy vocabulary part of IFED.

### In Scope
- Replace plan-centric configuration (`Client.compile(... population=...)`, `CompiledPlan.open(...)`) with a compiled PyTorch plan plus a native `Task` specification.
- Mirror platform concepts in Python: `Population`, `ComputationPolicy`, `AssignSeparationPolicy`, `Requirements`, and data-availability restrictions.
- Make task creation inert for interactive tasks; only `iterate(...)` starts a federated iteration.
- Replace public default `RoundInput` with a clearly named default `ModelState`; arbitrary custom server-state types remain supported.
- Expand `ifed.FunctionalModel` into the concise PyTorch authoring primitive for both loss-only and explicit-forward models.
- Provide an IFED-only interactive regression tutorial, with ordinary FedSGD and a local optimizer step.

### Out of Scope
- Implementing randomized/Poisson sampling, selection receipts, or privacy amplification claims in the platform.
- Adding Opaque’s sampler/loader hierarchy to IFED or changing Opaque in this delivery.
- Changing the established driver iteration lifecycle (`init → prepare → federate → aggregate → finalize`).

### API Contract
```python
model = ifed.FunctionalModel(
    params=params_template,
    data=Points,
    loss=loss,               # forward=None: loss(params, batch)
)
plan = ifed_client.pytorch.compile(
    model,
    init=init,
    prepare=prepare,
    aggregate=aggregate,
    finalize=finalize,
)
task = ifed_client.Task(
    plan=plan,
    population=ifed_client.Population(name="/hive", cardinality=8),
    policy=ifed_client.ComputationPolicy(
        assign_separation=ifed_client.AssignSeparationPolicy(iteration_delta=3),
    ),
    iterations=30,
    interactive=True,
)

run = client.create_task(task)        # registration only; no callback executes
result = run.iterate(ifed_client.ModelState(params=params)).result()
```

`run.iterate()` with no argument is permitted only for interactive iteration 1 and deliberately chooses the compiled plan’s `init` state; it is still visibly effectful because it starts a round. For non-interactive tasks, omitting `Task.initial_state` chooses the plan initializer, while supplying any state chooses that state.

# Technical Design

### Current Implementation
[client.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/client/src/ifed_client/client.py?type=file&root=%252F) currently combines PyTorch compilation, artifact upload, population/policy configuration, task creation, and execution in `Client.compile` / `CompiledPlan`. Its `Run.next(state=None)` maps an omitted first state to the driver’s `useInit` flag.

The driver already has the desired platform semantics: [Types.kt](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/driver/api/http/src/main/kotlin/Types.kt?type=file&root=%252F) defines native `FederatedTask`, `Population`, `ComputationPolicy`, and artifact-referencing `RoundInputRequest`; [FederatedTaskWorkflowImpl.kt](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/driver/core/src/main/kotlin/FederatedTaskWorkflowImpl.kt?type=file&root=%252F) waits for each interactive input, uses the initializer only for first-round `useInit`, and otherwise makes the uploaded artifact the iteration `sourceState`.

The existing [population.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/sdk/src/ifed/population.py?type=file&root=%252F) instead models Opaque-oriented `Cohort` scheduling metadata. It does not match the native population contract in [Types.kt](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/population/src/main/kotlin/Types.kt?type=file&root=%252F) or policy contract in [PolicyTypes.kt](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/common/types/src/main/kotlin/PolicyTypes.kt?type=file&root=%252F).

### Key Decisions
- **Keep the SDK and compiler boundary honest.** `ifed.FunctionalModel` remains a PyTorch-SDK authoring primitive, while new `ifed_client.pytorch.compile(...)` owns compiler and server-plan packaging dependencies. This avoids adding `ifed-client`’s compiler/server dependencies to the lightweight SDK and makes a future engine provide its own compile namespace.
- **Use native declarative task values.** Add frozen Python mirrors of driver population and computation-policy values, serialize them centrally when `Client.create_task(Task(...))` creates the existing driver payload, and derive data-availability field schemas from the compiled plan. Explicit restrictions override only the intended fields such as `min_count`, version, or slice.
- **Separate task registration from execution.** `Client.create_task` uploads/caches plan artifacts and registers a task. An interactive `Run` begins in a waiting state; only `Run.iterate(...)` signals a round. The driver protocol can retain `useInit` as a compatibility detail.
- **Make round recovery explicit.** `iterate` returns a `RoundHandle` with the task ID and iteration number; `RoundHandle.result(timeout=...)` polls the existing round-status endpoint. A timeout leaves the same handle usable, rather than advancing the client cursor into an unrecoverable state.
- **Do not expose transport-shaped state.** Retire exported default `RoundInput`; provide `ModelState(params=...)` solely for FunctionalModel’s default callbacks. Custom plans continue passing their own documented `ServerState` to `iterate`.
- **Retire IFED’s Opaque prototype types gradually.** Stop using SDK `Population`/`Cohort` in new IFED APIs and examples; retain a deprecated compatibility path until Opaque can translate its loader output into the new native `Task` values.

### Proposed Components
- **PyTorch compilation:** Extract the model compilation, callback resolution, artifact layout, schema metadata, and result decoding now concentrated in [_bundle.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/client/src/ifed_client/_bundle.py?type=file&root=%252F) into an engine-specific compiled-plan implementation returned by `ifed_client.pytorch.compile`.
- **Task specification and serialization:** Add client-side immutable `Task`, native `Population`, `ComputationPolicy`, `AssignSeparationPolicy`, `Requirements`, and data-availability values. `Task` owns `plan`, population, policy, iteration limit, mode, input timeout, and an omission-sensitive non-interactive initial-state option.
- **Task executions:** Replace `CompiledPlan.submit` / `open` as the primary surface with `Client.create_task`. A non-interactive execution exposes `result()`; an interactive `Run` exposes `iterate([server_state])`, `complete`, `cancel`, and status. Deprecated adapters preserve the prototype while callers migrate.
- **Functional model:** Evolve [functional.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/sdk/src/ifed/functional.py?type=file&root=%252F) to accept explicit `loss=` and optional `forward=`:
  - `forward=None`: `loss(params, batch) -> Tensor`, retaining the current forward-is-loss generated model.
  - `forward` supplied: `forward(params, batch) -> Output` and `loss(params, output, batch) -> Tensor`; generated methods rebuild the explicit parameter map for both callbacks.
  - Preserve the current positional `loss_fn` form temporarily as a deprecated adapter.

### Data Flow
```mermaid
graph LR
  M[FunctionalModel] --> C[PyTorch compile]
  C --> P[Compiled plan]
  P --> T[Native Task]
  T --> D[Client create task]
  D --> R[Waiting Run]
  S[ServerState or ModelState] --> I[iterate]
  I --> R
  R --> H[RoundHandle]
  H --> O[Round result]
```

### Compatibility
Opaque’s eventual `grad_fn(params, cohort, ...)` will construct one native interactive `Task` from its own cohort policy, then call `run.iterate(ModelState(params)).result()` for every gradient request. It will never call the plan initializer for externally owned model weights. This delivery keeps that adapter outside IFED and preserves old prototype calls behind deprecation while it migrates.

# Testing

### Validation Approach
Extend the existing stub-driver protocol coverage in [test_client.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/client/tests/test_client.py?type=file&root=%252F), which already exercises real pickled phase execution and HTTP artifact handling. Keep generated-model tests in [test_functional.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/sdk/tests/test_functional.py?type=file&root=%252F).

### Key Scenarios
- `ifed_client.pytorch.compile` accepts a FunctionalModel and explicit callbacks, produces the existing agent/server artifacts, and preserves callback result decoding.
- Native task values serialize to the current driver `FederatedTask` schema, including exact cardinality, version range, assign separation, requirements, compile-derived datasets, and explicit data-policy overrides.
- Interactive `create_task` does not invoke `init`; first `iterate()` submits the initializer source, while `iterate(ModelState(...))` uploads and submits caller-owned weights. Omitted state after iteration 1 is rejected.
- `RoundHandle.result()` returns the decoded final state, surfaces driver failure/cancellation, and can be called again after a client-side timeout for the already-submitted iteration.
- Non-interactive tasks run from the compiled initializer when `initial_state` is omitted and use the supplied state when it is present.
- FunctionalModel validates both supported function-signature forms, generates the appropriate TorchScript methods, and compiles through the real compiler.
- Deprecated `compile` / `open` / `submit` paths retain their documented behavior during migration.

### Documentation Validation
Run the relevant Python client and SDK test suites; execute the refactored functional-regression example in local simulation when its IFED runtime prerequisites are available.

# Delivery Steps

### ✓ Step 1: Establish explicit PyTorch model and compilation boundaries
PyTorch plans are compiled independently of task population and execution transport.

- Evolve [functional.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/sdk/src/ifed/functional.py?type=file&root=%252F) so `FunctionalModel` supports keyword `loss` with optional `forward`, while retaining the current loss-only construction as a deprecated adapter.
- Validate the two signature contracts and generate TorchScript-compatible `forward`/`loss` methods that preserve explicit parameter dependencies.
- Introduce `ifed_client.pytorch.compile(...)` and its compiled-plan contract, moving engine-specific artifact construction from [client.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/client/src/ifed_client/client.py?type=file&root=%252F) / [_bundle.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/engine/pytorch/python/client/src/ifed_client/_bundle.py?type=file&root=%252F) without moving compiler dependencies into the SDK.
- Extend SDK tests for both FunctionalModel forms and compiler output; extend client tests for the extracted compile contract.

### ✓ Step 2: Implement declarative native tasks and recoverable interactive rounds
Clients create IFED-native tasks, and each interactive iteration is an explicit recoverable operation.

- Add immutable Python task-spec mirrors for native population, computation restrictions, requirements, and data availability; materialize compile-derived dataset fields plus explicit overrides into the existing HTTP task payload.
- Refactor `Client` to upload plan artifacts and implement `create_task(Task)`, returning a non-interactive execution with `result()` or an interactive `Run` in the driver’s waiting state.
- Replace the primary `CompiledPlan.open` / `Run.next` workflow with `Run.iterate([server_state]) -> RoundHandle`; keep `useInit` internal, permit omitted state only for the first round, and add `RoundHandle.result()` polling/retry behavior.
- Rename the default FunctionalModel state from `RoundInput` to `ModelState`; preserve arbitrary custom server-state objects and retain legacy surface adapters with deprecation warnings.
- Retire new usage of SDK Opaque-oriented `Population` / `Cohort` while keeping a temporary compatibility path; add protocol tests for initialization choice, state upload, timeout recovery, completion, native policy serialization, and non-interactive initial-state behavior.

### ✓ Step 3: Publish the neutral IFED interactive-regression tutorial
The public example demonstrates a reusable interactive IFED task without Opaque or differential-privacy semantics.

- Refactor [main.py](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/examples/functional-regression/main.py?type=file&root=%252F) to compile a FunctionalModel, construct a native interactive `Task`, and call `iterate(ModelState(params)).result()` once per locally optimized round.
- Remove custom clipping, noise, and Opaque-oriented language from the tutorial; use the default gradient sum and an ordinary local SGD update.
- Update the example README, client package exports/docstrings, and [server-callbacks.md](air-file://m1cr3p9dp722btkhusqq/Users/evgeny.grigorenko/Workspaces/jbr-fed/ifed/docs/tasks/pytorch/server-callbacks.md?type=file&root=%252F) to accurately describe runtime initialization, server-state ownership, interactive versus non-interactive tasks, and the Opaque-adapter boundary.
- Run the focused SDK/client tests and the local-simulation example when runtime prerequisites are present.

### ✓ Step 4: Auto-discover local simulation configuration
Examples and client sessions without an explicit or environment-provided server endpoint discover a committed `simulation.yaml` for local execution.

- Add the functional-regression simulation topology as a committed configuration rather than synthesizing it from a flat data file.
- Make `Client` discover `simulation.yaml` when simulation mode is selected without an explicit data specification, while preserving explicit simulation inputs as a compatibility override.
- Ensure explicit `server=` and `IFED_SERVER` continue to select deployments and never trigger local configuration discovery; cover precedence and discovery behavior with focused tests and tutorial documentation.

### ✓ Step 5: Verify the local tutorial end to end
Build or select the repository's current simulator launcher and execute the functional-regression tutorial against its committed local topology.

- Diagnose and resolve integration gaps exposed by a real local simulation, without masking failures through legacy launchers.
- Validate that compilation, simulator startup, task registration, one interactive round, and result decoding complete successfully.

# SDK Consolidation Follow-up

The prototype is intentionally still early. Replace the split public `ifed` / `ifed_client` API with one clean `ifed` SDK surface; do not retain compatibility aliases, deprecated adapters, or dual canonical concepts.

### ✓ Step 6: Design the clean public SDK move
The migration has one canonical installation (`ifed-sdk`) and one import namespace (`ifed`). The client prototype is early, so remove the old package and API shapes rather than provide re-exports, warnings, aliases, or adapters.

#### Target public API

```python
import ifed

model = ifed.FunctionalModel(params=params_template, data=Points, loss=loss)
plan = ifed.pytorch.compile(model)
task = ifed.Task(
    plan=plan,
    population=ifed.Population(name="/hive", cardinality=8),
    policy=ifed.ComputationPolicy(
        assign_separation=ifed.AssignSeparationPolicy(iteration_delta=3),
    ),
    iterations=30,
    interactive=True,
)

with ifed.Client() as client:
    run = client.create_task(task)
    result = run.iterate(ifed.ModelState(params)).result()
```

- Keep PyTorch authoring primitives (`Dataset`, `FederatedModel`, `FunctionalModel`, `Flow`, and metrics) at the top level, as today.
- Add the engine-neutral execution surface at the top level: `Client`, `Task`, native `Population`, `ComputationPolicy`, `AssignSeparationPolicy`, `Requirements`, `DataAvailability`, `Execution`, `Run`, `RoundHandle`, `DriverError`, and `IterationTimeoutError`.
- Publish `ifed.pytorch.compile` and its `CompiledPlan` result as the engine-specific boundary. `ModelState` is the default FunctionalModel server state; `AgentState` and `RoundMarker` stay implementation details, while callers consume the returned result value directly.
- Delete, rather than deprecate, `ifed_client`, `Client.compile`, `CompiledPlan.submit`, `CompiledPlan.open`, `Run.next`, `RoundInput`, the SDK `Cohort`, and the schema-free `Population(uri, datasets)`. The native `Population(name, cardinality, version)` takes the top-level name.

#### Package and dependency layout

- Move the client modules into `engine/pytorch/python/sdk/src/ifed`: public values in `task.py` and `client.py`, PyTorch artifact construction in `pytorch.py`, and private HTTP, simulation, dataset, callback-bundle, and default-state helpers under `_*.py`. Rewrite all intra-package imports from `ifed_client` to `ifed`.
- Move the focused client and simulator tests into `engine/pytorch/python/sdk/tests`, so the single distribution tests every exported surface. Delete the `engine/pytorch/python/client` package and remove it from the uv workspace and workspace source declarations.
- Make `ifed-sdk` directly depend on `ifed-compiler`, `ifed-server`, `cloudpickle`, and `pyyaml`, in addition to its existing PyTorch dependencies. This is deliberately one full PyTorch researcher SDK: compilation, task declaration, HTTP transport, and local simulation are all available through the one import. Preserve `ifed-compiler` and `ifed-server` as separate internal distributions because the SDK consumes them and the server runtime packages them independently.
- Update the executor callback pickling registration for the relocated module names. The server plan still packages default callback/state definitions by value, so executor environments remain independent of client-side transport and simulation code.

#### Consumers, documentation, and paired Opaque change

- Update the functional-regression example, tests, client documentation, callback documentation, workspace README, and project manifests to use only `ifed`. Remove all `ifed-client` dependencies and sources from the tutorial environments.
- Update the in-repository Opaque regression example to the new task values and imports. Coordinate the equivalent import/API update in the sibling Opaque checkout as a paired integration change; do not retain an IFED compatibility package for it.
- Replace the stale prototype tutorial narrative (`compile`/`submit`/`open`/`next`) with the declarative `ifed.pytorch.compile` → `ifed.Task` → `Client.create_task` → `Run.iterate` lifecycle. Retain the explicit first-round initializer and caller-owned server-state semantics established by the current design.

#### Implementation and validation sequence

### ✓ Step 7: Relocate the SDK implementation
Relocate the implementation and its tests into the SDK package, update package metadata/workspace membership, and make the new top-level and `ifed.pytorch` exports the only public imports.

### ✓ Step 8: Remove legacy client concepts and update consumers
Remove the legacy client package, old execution adapters, and branch-only population/cohort code; update every in-repository caller, documentation example, and dependency source in the same change.

### ✓ Step 9: Cover relocation and package isolation
Update cloudpickle-by-value coverage plus task/round protocol tests under the new module paths, adding installation-isolation coverage that imports `ifed` from the built SDK artifact without an `ifed_client` package present.

### ✓ Step 10: Validate the consolidated SDK
Run the complete relocated Python SDK/client test suite, build the SDK wheel, resolve both tutorial environments with `uv`, and execute one local functional-regression round. Repeat the remote-server tutorial smoke test when the source launcher/runtime prerequisites are available.