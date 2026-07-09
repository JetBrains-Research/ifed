---
sessionId: session-260709-001022-122q
---

# Requirements

### Overview & Goals
Enable the Python federated client to work cleanly from an existing plan folder, not only from an in-memory `ifed.FunctionalModel` plus separately supplied callbacks. The outcome should let researchers point `Client.compile(...)` at a folder-based task layout that already follows IFED’s multi-file PyTorch plan conventions.

### Scope
#### In Scope
- Support `Client.compile(model=...)` when `model` is a plan directory or plan file that already defines the server callbacks and model code.
- Preserve the existing `FunctionalModel` flow, including default callback synthesis from `ifed_client._defaults`.
- Reuse existing multi-file plan conventions already supported by the compiler and server runtime.
- Add automated coverage for folder-based client compilation and submit flows.
- Update developer-facing docs and examples to describe the new supported shape.

#### Out of Scope
- Replacing the existing `FunctionalModel` API.
- Changing driver, assigner, or executor workflow semantics.
- Introducing a new task protocol beyond the current agent-plan/server-plan artifact pair.

### Functional Requirements
- `engine/pytorch/python/client/src/ifed_client/client.py` should continue accepting `FunctionalModel` inputs, while also supporting a path to a plan file or plan directory as a first-class workflow.
- When a folder-based plan is used, the client should derive the needed model/callback information from the plan contents instead of forcing callers to pass `init`/`prepare`/`aggregate`/`finalize` manually.
- Multi-file plans must continue to resolve sibling imports and packaged local sources consistently with the current compiler/runtime behavior.
- The resulting artifacts must stay compatible with the existing executor/server loading path.
- Error messages should clearly distinguish unsupported plan shapes from missing callbacks or invalid plan structure.

# Technical Design

### Current Implementation
- `engine/pytorch/python/client/src/ifed_client/client.py` drives the user-facing session API. `Client.compile()` currently compiles the model, builds `agent-plan.zip` and `server-plan.zip`, uploads both, and returns `CompiledPlan`.
- `engine/pytorch/python/client/src/ifed_client/_bundle.py` contains the core plan-building helpers:
  - `compile_model()` already accepts either a `FunctionalModel` or a filesystem path and delegates to `ifed_compiler.compile_plan(...)`.
  - `resolve_callbacks()` only auto-fills missing callbacks for `FunctionalModel`; non-functional path-based plans must provide all callbacks manually.
  - `build_server_plan()` currently always writes `callbacks.pkl` plus `env/pyproject.toml`.
- `engine/pytorch/python/compiler/src/ifed_compiler/plan.py` already supports directory-based and multi-file plan loading via `_load_plan(...)`, including sibling imports and workspace/local-package source resolution.
- `engine/pytorch/python/server/src/ifed_server/phases.py` already supports two server-plan shapes:
  - pickled callback bundles via `callbacks.pkl`
  - source-based module plans loaded from extracted Python files
- `engine/pytorch/common/src/main/kotlin/PlanBundle.kt` already preserves arbitrary server-plan files/directories when unpacking the server zip, as long as `env/pyproject.toml` is present.
- `examples/pytorch-multi-file/README.md` documents the existing folder-based/multi-file plan convention on the tool side, but the federated client docs in `docs/dev/federated-client.md` still describe the client around `FunctionalModel` + pickled callbacks.

### Key Decisions
- Keep the existing `FunctionalModel` path unchanged and add folder-based support as a parallel branch inside the client helper layer. This minimizes risk to the already-tested opaque-style flow.
- Reuse the compiler’s existing plan-directory discovery rules instead of inventing a second loader in the client. The client should follow the same conventions already enforced by `ifed_compiler.plan`.
- Prefer building a source-backed server plan for folder-based inputs, while retaining pickled callback bundles for `FunctionalModel`. This matches the runtime’s existing dual loading mode in `ifed_server.phases.run_phase(...)` and avoids forcing ordinary plan folders through `cloudpickle`.

### Proposed Changes
- Extend the client-side bundle helper layer to distinguish between:
  - `FunctionalModel` inputs, which keep generating temporary plan code and pickled callback bundles.
  - path-based plan inputs, which are inspected for server callbacks and packaged as source files/directories plus `env/pyproject.toml`.
- Introduce a small plan-introspection helper in `engine/pytorch/python/client/src/ifed_client/` that can:
  - load a plan file/directory using the same conventions as the compiler,
  - locate required callbacks (`prepare`, `aggregate`, `finalize`, optional `init`),
  - determine the result type from `finalize` annotations for `CompiledPlan._await_result(...)`.
- Update `Client.compile()` so the callback resolution / server-plan packaging branch is driven by the input type rather than assuming everything becomes `callbacks.pkl`.
- Preserve `data_availability_from_config(...)` and the agent-plan artifact format exactly as today, since those are already derived from compiled `config.json` and consumed by the Kotlin runtime.

### File Structure
- **Modify** `engine/pytorch/python/client/src/ifed_client/client.py`
  - Route compile flow through the new folder-aware bundle/introspection helpers.
- **Modify** `engine/pytorch/python/client/src/ifed_client/_bundle.py`
  - Split functional vs. source-plan handling.
  - Add helpers for packaging source-backed server plans and for deriving callback metadata from plan paths.
- **Create or modify helper module under** `engine/pytorch/python/client/src/ifed_client/`
  - Encapsulate plan loading / callback discovery if that logic would otherwise bloat `_bundle.py`.
- **Modify** `engine/pytorch/python/client/tests/test_client.py`
  - Add end-to-end stub-driver coverage for folder-based plan compile + submit.
- **Add test fixture(s)** under `engine/pytorch/python/client/tests/`
  - Provide a minimal folder-based multi-file plan with typed callbacks.
- **Modify** `docs/dev/federated-client.md`
  - Document the new folder-based workflow and how it differs from `FunctionalModel`.
- **Optionally modify** `examples/` docs if a client-facing example is needed to show the supported folder layout.

### Architecture Diagram
```mermaid
graph LR
  User[Client.compile input] --> Branch{Input type}
  Branch -->|FunctionalModel| Gen[Generate temp plan + callbacks.pkl]
  Branch -->|Plan path| Src[Load plan folder + package source files]
  Gen --> Agent[agent-plan.zip]
  Src --> Server[server-plan.zip]
  Gen --> Server
  Agent --> Driver[Driver task submission]
  Server --> Driver
  Driver --> Runtime[Executor / ifed_server.phases]
```

### Risks
- **Plan-loading drift:** duplicating compiler logic in the client could create inconsistent behavior for multi-file imports or workspace packages.
  - Mitigation: keep discovery rules aligned with `ifed_compiler.plan` and centralize the client’s loader wrapper.
- **Type reconstruction regressions:** folder-based plans may use custom state/result classes that `CompiledPlan` must deserialize correctly.
  - Mitigation: derive result types from the discovered `finalize` signature just as the current callback path does, and cover this in tests.
- **Server-plan packaging mismatch:** source-based zips must remain compatible with `PytorchServerPlanBundle.load(...)` and `ifed_server.phases.run_phase(...)`.
  - Mitigation: preserve `env/pyproject.toml` and package source files in the same flat/package-directory shape already expected by the Kotlin loader and Python runtime.

# Testing

### Validation Approach
Validate the feature at the Python client layer with stub-driver tests that execute real server phases, because `engine/pytorch/python/client/tests/test_client.py` already exercises the client artifact protocol without needing the full Kotlin stack.

### Key Scenarios
- Compile and submit a `FunctionalModel` plan to confirm the existing `callbacks.pkl` flow still works unchanged.
- Compile and submit a folder-based plan path containing server callbacks and a model, and verify the released result is decoded into the expected typed return object.
- Exercise a multi-file folder-based plan to confirm sibling imports survive client-side loading and server-side execution.

### Edge Cases
- Missing required callback in a folder-based plan should fail early with a clear validation error.
- Invalid plan path or unsupported input type should produce deterministic client-side errors.
- Folder-based plans with optional `init` omitted should still work when the caller provides source state on submit, consistent with existing runtime behavior.

### Test Changes
- Extend `engine/pytorch/python/client/tests/test_client.py` with path-based compile coverage.
- Add focused fixture modules under the client test tree for single-file and/or multi-file source-plan inputs.
- Update docs/examples only after test-backed behavior is defined, so the published workflow matches the implemented contract.

# Delivery Steps

###   Step 1: Add folder-aware plan inspection and packaging to the Python client
`ifed_client` can distinguish `FunctionalModel` inputs from filesystem-based plans and build the correct server artifact for each path.
- Update `engine/pytorch/python/client/src/ifed_client/_bundle.py` to branch between generated functional plans and source-backed plan paths.
- Reuse existing compiler-style plan loading conventions to discover callbacks and result types from plan files/directories.
- Keep the existing `callbacks.pkl` bundle flow for `FunctionalModel`, while packaging source files plus `env/pyproject.toml` for folder-based plans.

###   Step 2: Wire the new path through the session API and preserve submit/result behavior
`Client.compile()` and `CompiledPlan` support folder-based plans without changing the downstream task submission contract.
- Modify `engine/pytorch/python/client/src/ifed_client/client.py` to call the new bundle/introspection helpers.
- Ensure `CompiledPlan` still records the correct result type for `load_state(...)` when the plan comes from source files instead of pickled callbacks.
- Preserve existing task spec generation, data availability derivation, and source-state upload behavior so only the artifact construction path changes.

###   Step 3: Add regression coverage and refresh documentation
The new folder-based workflow is test-covered and documented alongside the existing functional flow.
- Extend `engine/pytorch/python/client/tests/test_client.py` with an end-to-end folder-based compile/submit scenario using the existing stub driver.
- Add minimal test fixtures for source-backed plan folders, including a multi-file import case if needed to mirror current compiler conventions.
- Update `docs/dev/federated-client.md` and any supporting example/docs references to explain when to use `FunctionalModel` versus a folder-based plan path.