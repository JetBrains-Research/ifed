# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

> **Human readers:** this file is Claude-targeted. For human-facing documentation start at [`docs/`](docs/README.md) — the docs tree is split into [task writers](docs/tasks/README.md) (data scientists writing plans) and [platform developers](docs/dev/README.md) (engineers extending IFED).

## Build Commands

```bash
# Build all services (without tests)
./gradlew build -x test

# Build the Tool (CLI) fat JAR
./gradlew :tool:shadowJar

# Run all tests
./gradlew test

# Run a specific test class
./gradlew :driver:server:test --tests "End2EndTest"
./gradlew :driver:server:test --tests "DriverTest"

# Run a single module's tests
./gradlew :executor:core:test

# Publish agent SDK to Maven
./gradlew publish
```

## Running Services

```bash
# Generate TLS certificates (required before first run)
cd temporal && ./generate_certs.sh

# Start all services in Docker
docker-compose up --build
```

### Ports

| Service          | Docker  | Local Dev |
|------------------|---------|-----------|
| Temporal gRPC    | 15000   | 55000     |
| Temporal HTTP    | 15001   | 55001     |
| Artifact Storage | 15003   | 55003     |
| Driver           | 15004   | 55004     |
| Assigner         | 15005   | 55005     |
| Executor         | 15006   | 55006     |
| Temporal UI      | -       | 55007     |
| API Gateway      | 15080   | -         |

Every service in Docker exposes port `8000` internally (via `PORT` env var).

## Architecture

IFED (Intelligent Federated Execution Driver) orchestrates federated computations. A **federated task** runs multiple **iterations**, each following a prepare → federate → aggregate → finalize cycle:

1. **Prepare**: Executor splits server state into agent-specific states
2. **Federate**: Agents compute locally on their private datasets
3. **Aggregate**: Executor combines agent contributions
4. **Finalize**: Executor produces next iteration's server state

### Core Services

- **Driver** (`driver/`) — Temporal workflows (`FederatedTaskWorkflow`, `FederatedIterationWorkflow`) orchestrating task lifecycle
- **Assigner** (`assigner/`) — Matches agents to iterations via Temporal search attributes (`POPULATION`, `ASSIGNABLE`), manages `AgentSessionWorkflow`
- **Executor** (`executor/`) — Temporal activities for init/prepare/aggregate/finalize; delegates to engine factories
- **Engine** (`engine/`) — Computation backends behind `ServerEngine`/`AgentEngine` interfaces
- **Agent** (`agent/`) — `AgentRuntime` (task execution loop) and `AgentHive` (multi-agent spawner)
- **Tool** (`tool/`) — CLI (`ifed task {kotlin,pytorch,run,play,status,logs}`, `ifed data {new,store,list,info,read}`)

### Temporal Workflow Hierarchy

```
FederatedTaskWorkflow (driver)
  └── FederatedIterationWorkflow (per iteration)
        ├── extractAgentPlan activity
        ├── prepare activity
        ├── [wait for agent proposals/submissions via signals]
        ├── aggregate activity
        └── finalize activity

AgentSessionWorkflow (assigner)
  └── assigns agents to matching iterations
```

### Engine Architecture

Two factory strategies control how engines execute:

- **InprocServerEngineFactory** — Runs engines in the same JVM process (no isolation)
- **SandboxServerEngineFactory** — Spawns isolated worker processes from embedded JAR, communicates via protobuf RPC (`SandboxEngine` gRPC service)

Engine types: `KOTLIN` (Kotlin DSL via reflection + dynamic protobuf serialization), `PYTORCH` (PyTorch via TorchScript + libtorch C++ bridge), `TFF` (TensorFlow Federated via JNI).

The sandbox system has several layers: `engine/sandbox/api/` (protobuf definitions), `engine/sandbox/pool/` (worker pool), `engine/sandbox/isolation/` (OS-level isolation with macOS implementation), `engine/sandbox/server/proxy/` and `engine/sandbox/agent/proxy/` (engine proxies).

### PyTorch Engine

**Package catalog and simulation service envs**. The set of Python packages
allowed for tasks is exposed at `GET /executor/v1/catalog`. `ifed task run`
uses the task-local `<task-dir>/.venv`, created or reused with `uv sync
--project <task-dir>`, for PyTorch task compilation. Local simulation prepares
service-owned files under `~/.ifed/pytorch/env/sim`: `executor/venv`,
and `executor/catalog.json`. Remote task runs fetch the executor catalog and do
not create `~/.ifed/pytorch/env/<server>`.
Agent-side native dependency resolution uses the agent build's bundled
`bridge-version.txt`, not the executor catalog. `pyproject.toml` dependencies
are parsed and checked against the selected catalog before the task runs.
`ifed task pytorch` and `ifed upgrade` do not download PyTorch native libs.
Kotlin tasks have no dependency management yet (deferred).

The PyTorch engine (`engine/pytorch/`) compiles Python `plan.py` files into TorchScript artifacts:

- **Plan compilation** (`compile_plan.py`): Finds `nn.Module` subclass → `torch.jit.script` → `.pt` model. Extracts config from `model.federate()`. Compiles virtual dataset builders via `torch.jit.script`.
- **Config types** (`FederateConfigJson.kt`): Typed Jackson data classes for the config JSON (replaces `Map<String, Any?>`). Used by both tool and agent.
- **C++ bridge** (`training_loop.cpp`): libtorch-based training loop and builder execution. Builders run record-by-record with `Optional` return (`IValue::isNone()` for filtering/stopping).
- **Agent engine** (`PytorchAgentEngine.kt`): Materializes datasets, runs builders, calls C++ training.

**Server bridge libpython resolution.** The server-side embedded CPython bridge
(`engine/pytorch/server`) is built without baked-in libpython linkage (`-undefined
dynamic_lookup` on macOS, `-Wl,--unresolved-symbols=ignore-in-shared-libs` on
Linux); the build no longer hard-codes the build host's Python framework path. At
runtime, the venv is probed (`PytorchServerRuntimeProbe`) to discover the
absolute libpython path, which is passed to sandbox workers via the
`IFED_LIBPYTHON_PATH` env var; `PytorchServerBridge.setup()` calls
`nativePreloadLibpython` to `dlopen(..., RTLD_GLOBAL)` it before
`Py_Initialize`. Wired in `Simulator` and the production executor `Main`.

**Dataset definitions** use `ifed.Dataset` base class with typed field descriptors:

```python
class Iris(ifed.Dataset):
    sepal_length = field(float)
    sepal_width = field(float)
    petal_length = field(float)
    petal_width = field(float)
    species = field(int)
```

The `_DatasetMeta` metaclass auto-generates `Iris.Record` as a NamedTuple with the same field names. Field descriptors support `field(dtype)` for scalars, `field(dtype, size=N)` for N-element vectors, and `state(dtype)` for builder state variables.

**Signature-driven data binding**: Model methods declare which datasets they consume via type annotations — `forward(self, data: Iris)` instead of the old `FederateConfig(inputs=[...], target=...)`. The compiler inspects `forward()` and `loss()` signatures to auto-derive `forward_params` and `loss_params`.

**Loss method**: Models must define a `loss(self, output, ...)` method (the only way to define loss). It receives the forward output plus any additional dataset parameters.

**Config**: Models define training hyperparameters via a `@staticmethod federate()` method returning `FederateConfig`.

**Virtual datasets** use `make()` builders on Dataset subclasses:

```python
class Transformed(ifed.Dataset):
    features = field(float)
    label = field(int)
    counter = state(int)  # state persists across calls

    def make(self, r: Iris.Record) -> Optional[Transformed.Record]:
        if r.sepal_length.item() < 0:
            return None  # filter
        self.counter += 1
        return Transformed.Record(features=torch.relu(r.sepal_length), label=r.species)
```

Builder compilation: `cls.`/`self.` → `self.`, constructor calls → NamedTuple calls, `torch.jit.script` on generated `Builder(nn.Module)`. Builders can be transformers (take a source record) or generators (no input, produce records until returning `None`).

**Kotlin engine** uses `companion object { fun make() }` with nullable return for the same pattern.

Generator hard limit: `IFED_GENERATOR_LIMIT` env var (default 10000).

#### Text tokenization

`ifed.Tokenizer.from_file(path, max_len)` (in `__init__`) + `StringColumn.tokenize(tok, add_special_tokens=True)` (in `source()`) → `(input_ids, attention_mask)`, both `[N, max_len]` int64 (`input_ids` pad-filled with `pad_id()`, `attention_mask` 1/0 HF convention). Accessors: `vocab_size()`, `pad_id()`, `token_to_id(str)` (−1 if absent) — no `cls_id`/`sep_id`/`unk_id`. Native HF `tokenizers` via Rust C FFI bound in the agent bridge (CMake FetchContent + cargo, linked `--whole-archive`/`-force_load`) — no Python at training time. The `tokenizer.json` is baked into `model.pt` via the `torch.classes.ifed.Tokenizer` custom-class `def_pickle` (no separate artifact, no catalog dep). Build now needs a Rust toolchain (bridge Dockerfiles include it). Example: `examples/pytorch-text-classification/`.

#### GPU Support

The PyTorch engine supports GPU execution via CUDA (Linux) and MPS/Metal (macOS). GPU availability is detected at agent startup via the libtorch bridge, not via oshi display adapter enumeration. The diagnostic smoke test runs a real forward+backward pass on the GPU device to prove it works.

**Supported backends:**
- **CUDA** (Linux x86_64) — requires `IFED_ALLOW_PYTORCH_CUDA=true` to download the CUDA-enabled libtorch variant
- **MPS** (macOS arm64) — works out of the box with the standard macOS libtorch (no special variant needed)

**Device selection** is controlled by `Requirements.gpu` in the task spec:
- `gpu: true` — force GPU execution (CUDA on Linux, MPS on macOS; fails if unavailable)
- `gpu: false` — force CPU execution
- `gpu: null` (default) — auto-detect: use GPU if available, fallback to CPU

**Detection:** C++ functions `pytorch_gpu_device()` and `pytorch_gpu_device_name()` check CUDA first, then MPS, returning `"cuda"`, `"mps"`, or `"cpu"`. Kotlin `LibtorchBridge.detectDevice()` delegates to this.

**Environment variables:**
- `IFED_ALLOW_PYTORCH_CUDA` — set to `true` to download the CUDA-enabled libtorch variant on Linux (default: `false`). Not needed on macOS (MPS comes with standard libtorch). Read once at agent startup in `AgentConfig`.
- `LIBTORCH_VARIANT` — Gradle property or env var for build system: `"cpu"` (default) or `"cuda"` (CUDA 12.4)

**Data flow:** Model and batch tensors are moved to the target device in the C++ training loop. Datasets are materialized as CPU safetensors on disk; batches are transferred to device per-batch during training. `save_safetensors()` calls `.cpu()` before serialization.

**Sandbox GPU access:**
- **Linux:** When `IFED_ALLOW_PYTORCH_CUDA=true`, the sandbox mounts `/dev/nvidia*` devices and NVIDIA driver library paths (`IsolationConfig.gpuEnabled`).
- **macOS:** The sandbox profile allows IOKit and Metal framework access for MPS.

**Build variants:**
```bash
# CPU build (default)
./deploy.sh linux-x86_64

# CUDA build
./deploy.sh linux-x86_64 --variant cuda
```

### Interactive tasks

Interactive tasks (`FederatedTask.interactive`) gate every iteration on a client-submitted
round input. As of the SDK-4.0 lifecycle the driver contract is **acknowledged and explicit**
(see `docs/dev/federated-client.md`, `docs/dev/opaque-federated.md`, `docs/tasks/ifed-run.md`):

- **Acknowledged Updates, not signals.** `FederatedTaskWorkflow` exposes `@UpdateMethod`
  `submitRound`/`complete` (+ validators) and a `getTaskState()` query; the deprecated
  `submitRoundInput`/`completeTask` signals + `getRound` query remain one release for wire
  compat. Endpoints `POST /driver/v1/tasks/{id}/rounds`, `GET .../rounds/{n}`,
  `POST .../{id}:complete`. The validator enforces one-round-outstanding (409 →
  `RoundInProgressError`), rejects `round <= completedRounds` as `ALREADY_FINALIZED` (replayed
  as an idempotent ACK), and orders complete/cancel against in-flight rounds.
- **Explicit task states.** `FederatedTaskStatus.state: TaskState?`
  (`STARTING`/`WAITING_FOR_ROUND_INPUT`/`RUNNING`/`COMPLETING`/`SUCCEEDED`/`FAILED`/`CANCELLED`/`IDLE_DEADLINE_EXCEEDED`),
  merged in `DriverCore.getTaskStatus` from the workflow query + `WorkflowExecutionStatus`.
  Progress (`totalIterations`, `percentage`) is nullable — unbounded tasks report neither.
- **Unbounded + idle deadline.** `WorkflowTask.iterationCount: Long?` (`null` = unbounded,
  interactive only) with `continueAsNew` at round boundaries carrying `RolloverState`;
  `idleDeadline` bounds only the between-rounds wait (exhaustion → `IDLE_DEADLINE_EXCEEDED`).
- **Durable round manifests.** A driver-queue `RoundCatalogActivity` writes
  `tasks/<id>/rounds/<n>.json` (+ `final.json`) to artifact storage instead of growing
  workflow memory; `getRound` reads the manifest, and a result past `roundRetentionDays`
  (default 7) returns HTTP 410 → `RoundResultExpiredError`.
- **Client-generated task IDs.** `Client.create_task` sets `taskId = task-<uuid>` +
  `REJECT_DUPLICATE`; a duplicate create returns the existing task's status (idempotent).

`FederatedIterationWorkflow` and the agent flow are untouched — the round input becomes the
iteration's `sourceState`. Companion pieces:

- **`ifed.FunctionalModel`** (`sdk/src/ifed/functional.py`) — generates a jit-compatible
  `FederatedModel` from a functional `loss_fn(params, data)` with explicit params
  (forward-is-loss + identity `loss` method); default flow is FedSGD so agents return
  gradients through the unchanged TorchScript/C++ pipeline.
- **Pickled server plans** — a server-plan zip of `callbacks.pkl` (cloudpickled
  init/prepare/aggregate/finalize) + `env/pyproject.toml`; `ifed_server.phases.run_phase`
  dispatches on its presence. Python-side states use the `IFCP` cloudpickle blob format;
  the agent-bound prepare output stays in the C++ `IFED` torch-pickle format (empty
  containers are not torch-pickleable — use non-empty placeholders in metrics).
- **`ifed` SDK 4.0** (`engine/pytorch/python/sdk`) — `ifed.pytorch.compile(model)` produces a
  reusable engine plan, and `Client.create_task(Task(...))` creates native tasks. `Client` is
  **endpoint-only** (no server → `ConfigurationError`; `close()` is transport-only); a local
  stack is stood up explicitly via the typed `ifed.Simulation([AgentGroup(...)])` context
  manager (sources `InlineRecords`/`LocalData`/`UrlData`), which the companion wheel
  `ifed-tool-jar` (`pip install ifed-sdk[simulation]`) supplies the tool JAR for. Interactive
  tasks wait until `run.iterate(state)` starts each round, so assign separation spans the
  task; one round outstanding at a time. Omitted callbacks default to broadcast/sum/identity
  (pickled by value). Examples: `examples/functional-regression/`,
  `examples/interactive-unbounded/`, `examples/opaque-federated-regression/`.
- **`ifed run` supervisor** (`tool/RunCmd.kt` and friends) — `ifed run [flags] <script> --
  [args]` supervises a Python script that drives interactive tasks: resolves one target
  (`--server` / `--simulate` / discovered `simulation.yaml`), injects `IFED_SERVER`, owns
  every reported task, and renders a live multi-task panel (`RunScreen`/`RunScreenModel`/
  `RunTailBuffer`; plain byte-forwarding fallback off-TTY). It shares an **acknowledged
  reporting channel** with the SDK over a loopback capability socket
  (`tool/RunReportingServer.kt` ↔ `ifed/_reporting.py`); absent its env vars every reporting
  call is a no-op, so scripts run identically under plain `python`.

The DP consumer (opaque, `opaque.federated`) ships per-client clipping as its pickled
`aggregate` and maps its own sampler/loader/cohort values onto native IFED task restrictions
(unbounded loaders → `iterations=None`); noise, optimizer, and accounting stay in the
researcher's local loop.

### Artifact Storage

Three backends behind `ArtifactStorageSpec` sealed class: `Gcs` (Google Cloud Storage), `Fs` (local filesystem), `Http` (HTTP API with signed URLs). Artifacts are referenced via `ArtifactReference(path, checksum)`.

### Error reporting

When an agent fails to execute a task phase (FEDERATE, PROPOSE, UPLOAD, SUBMIT), it classifies
the exception via `ErrorClassifier` into a closed `ErrorCategory` enum (DATASET_UNAVAILABLE,
ENGINE_CRASH, NETWORK, TIMEOUT, OUT_OF_MEMORY, SANDBOX_FAILURE, CHECKSUM_FAILED, INVALID_CONFIG,
UNKNOWN). Reports contain only category + phase + identifiers — no free-form messages, no
stack traces. `AgentRuntime.recordFailure` posts a single-entry `AgentAbortBatch` directly
to `POST /assigner/v2/task:abort` via `AssignerApi.abort`; failures in the call
are swallowed so error reporting never destabilizes the agent. `TaskHistory.hasFailure` gates
retries, so an agent emits at most one report per iteration.
The assigner fans out one `FederatedIterationWorkflow.abort(AgentAbort)` signal per entry;
the iteration workflow accumulates each abort into its own state (capped at 1000) and exposes
the current aggregate via the `getAbortStats` query (`IterationErrorStats` with countsByPhase +
countsByCategory + distinctAgentIds). The iteration signals its parent
`FederatedTaskWorkflow.reportIterationAborts` exactly once, at the end of `execute` — mid-iteration
stats must be read off the iteration workflow directly, not the parent. The task workflow merges
per-iteration stats into `TaskErrorStats`, exposed via the `getErrorStats` query and surfaced
in `FederatedTaskStatus.errors`. The CLI renders category counts in both TUI and `--plain` modes.

### CLI TUI

`ifed task run` renders a Mordant-framed live-updating panel via `TaskRunningScreen` while it waits (unless `--no-wait`). `task run --resume <task-id>` attaches to an existing remote task (skips upload/create, compiles the local plan only for `export`) and waits on it — `TaskRunCmd.waitForTask` is the shared poll/download/export helper. When `--plain` is set OR the terminal is not interactive, the renderer falls back to single-line carriage-return output (historical behaviour) plus a compact error summary. The `--plain` flag is available on `task run` and `task status`.

## Module Conventions

### Structure

Modules form a tree; **source files live only in leaf modules**:
```
service/
  ├── api/http/src/       # HTTP API types (@NoArg data classes)
  ├── api/temporal/src/   # Temporal workflow/activity interfaces
  ├── client/src/         # Client implementation
  ├── core/src/           # Workflow/activity implementations
  └── server/src/         # HTTP server + Temporal worker entry point
```

### Package Naming

Package = `org.jetbrains.ifed.{module.path}` where module path follows directory structure.
Proto message classes add suffix `proto` (e.g., `org.jetbrains.ifed.executor.api.proto`).
Do not use filesystem packages; declare packages only in file headers.

### Gradle

Every `build.gradle.kts` must include:
```kotlin
id("buildsrc.convention.kotlin-jvm")
```

The convention plugin (`buildSrc/src/main/kotlin/kotlin-jvm.gradle.kts`) provides:
- Java 17 toolchain
- gRPC BOM (1.65.1) for version alignment across Temporal SDK
- `@NoArg` annotation support (auto-generates default constructors)
- Unique JAR names derived from Gradle path (`:driver:server` → `driver-server-1.0.0.jar`)
- JUnit Platform + Testcontainers reuse

### Temporal Data Classes

Data classes for Temporal API must be annotated with `@NoArg` and have a default constructor filling all fields with defaults, but **fields themselves cannot have default values**:

```kotlin
@NoArg
data class WorkflowTask(
    val population: Population,
    val engine: ComputationEngine,
    val workDir: String
)
```

### Environment Configuration

Each service has `config.{env-type}.env` files:
- `docker` — Services communicating on Docker internal network
- `dev` — Services running locally or communicating with external endpoints
- `prod` — Kubernetes/Helm (via `{service}/stgn/values.yaml` or `{service}/prod/values.yaml` under `env:` key)

### Docker

- Dockerfiles live inside each service's project folder
- Every service container exposes port `8000` internally
- Host ports follow `1500X` (Docker) / `5500X` (local dev) convention

## Testing

Integration tests use `@Testcontainers` with Temporal server and GCS emulator. Tests spin up full service stacks (Driver, Assigner, Executor, AgentHive) and exercise end-to-end federated task flows.

Unit tests for activities use `runTest {}` coroutine scope with `InprocServerEngineFactory` and filesystem-backed artifact storage.

## Auxiliary
See @.claude/skills/project-conventions/SKILL.md for project conventions
