# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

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
| Temporal gRPC    | 50000   | 55000     |
| Temporal HTTP    | 50001   | 55001     |
| Artifact Storage | 50003   | 55003     |
| Driver           | 50004   | 55004     |
| Assigner         | 50005   | 55005     |
| Executor         | 50006   | 55006     |
| Temporal UI      | 50007   | 55007     |
| API Gateway      | 50080   | -         |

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
- **Tool** (`tool/`) — CLI (`ifed task {new,run,test,status,wait,view}`, `ifed data {spec,set,list,info,read}`)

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

The PyTorch engine (`engine/pytorch/`) compiles Python `plan.py` files into TorchScript artifacts:

- **Plan compilation** (`compile_plan.py`): Finds `nn.Module` subclass → `torch.jit.script` → `.pt` model. Extracts config from `model.federate()`. Compiles virtual dataset builders via `torch.jit.script`.
- **Config types** (`FederateConfigJson.kt`): Typed Jackson data classes for the config JSON (replaces `Map<String, Any?>`). Used by both tool and agent.
- **C++ bridge** (`training_loop.cpp`): libtorch-based training loop and builder execution. Builders run record-by-record with `Optional` return (`IValue::isNone()` for filtering/stopping).
- **Agent engine** (`PytorchAgentEngine.kt`): Materializes datasets, runs builders, calls C++ training.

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

### Artifact Storage

Three backends behind `ArtifactStorageSpec` sealed class: `Gcs` (Google Cloud Storage), `Fs` (local filesystem), `Http` (HTTP API with signed URLs). Artifacts are referenced via `ArtifactReference(path, checksum)`.

### Error reporting

Agents ship sanitized failure reports (no stack traces) to the server for aggregation; the driver exposes per-task and per-iteration statistics through the task-status HTTP endpoint.

Flow:
1. Agent catches exceptions at known lifecycle boundaries (`FEDERATE`, `PROPOSE`, `UPLOAD`, `SUBMIT`) inside `AgentRuntime.round()`. Round-level errors without an iteration context are dropped locally.
2. `ErrorSanitizer.sanitize(e)` turns the throwable into a short (<=200 char) redacted string. Paths, IPv4 addresses, and hex hashes >=16 chars are replaced with placeholders. Only `e.message` and `e::class.simpleName` are used; `e.stackTrace`/`e.cause` are never transmitted.
3. `ErrorReporter` buffers reports and flushes every 2s to `POST /assigner/v2/task:report-error` (gzip-compressed JSON body; same reliability model as log ingest — fire-and-forget).
4. `AssignerCore.reportErrors` groups the batch by `iterationId` and signals `FederatedIterationWorkflow.reportError` for each group. Stale-iteration signal failures are swallowed.
5. The iteration workflow caps raw reports at 1000, aggregates into `IterationErrorStats` (counts-by-phase, top-20 distinct `(message, phase)` tuples, distinct agent id list), and eagerly forwards the fresh stats to the parent task workflow via `reportIterationErrors`.
6. The task workflow maintains a `Map<iteration, IterationErrorStats>` and exposes the merged `TaskErrorStats` via `getErrorStats` query.
7. `DriverCore.getTaskStatus` queries both `getProgress` and `getErrorStats`, attaching the result to `FederatedTaskStatus.errors`. Errors surface even for completed tasks.
8. `ifed` CLI displays the stats: running — in the `TaskRunningScreen` panel; finished — as a summary table from `ifed task status`.

### CLI TUI

`ifed task wait` and `ifed task run` (when `--wait=true`) render a Mordant-framed live-updating panel via `TaskRunningScreen`. When `--plain` is set OR the terminal is not interactive, the renderer falls back to single-line carriage-return output (historical behaviour) plus a compact error summary. The `--plain` flag is available on `task run`, `task wait`, and `task status`.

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
- Host ports follow `5000X` (Docker) / `5500X` (local dev) convention

## Testing

Integration tests use `@Testcontainers` with Temporal server and GCS emulator. Tests spin up full service stacks (Driver, Assigner, Executor, AgentHive) and exercise end-to-end federated task flows.

Unit tests for activities use `runTest {}` coroutine scope with `InprocServerEngineFactory` and filesystem-backed artifact storage.

## Auxiliary
See @.claude/skills/project-conventions/SKILL.md for project conventions
