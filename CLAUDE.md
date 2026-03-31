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

- **Plan compilation** (`compile_plan.py`): Finds `nn.Module` subclass → `torch.jit.script` → `.pt` model. Extracts `federate_config()` for dataset/training config. Compiles virtual dataset builders via `torch.jit.script`.
- **Config types** (`FederateConfigJson.kt`): Typed Jackson data classes for the config JSON (replaces `Map<String, Any?>`). Used by both tool and agent.
- **C++ bridge** (`training_loop.cpp`): libtorch-based training loop and builder execution. Builders run record-by-record with `Optional` return (`IValue::isNone()` for filtering/stopping).
- **Agent engine** (`PytorchAgentEngine.kt`): Materializes datasets, runs builders, calls C++ training.

**Virtual datasets** use `@classmethod make()` on record dataclasses:

```python
@dataclass
class TransformedRecord:
    features: torch.Tensor = field()
    label: int = field()
    counter: int = 0  # state persists across calls

    @classmethod
    def make(cls, r: "IrisRecord") -> "Optional[TransformedRecord]":
        if r.sepal_length.item() < 0:
            return None  # filter
        cls.counter += 1
        return cls(features=torch.relu(r.sepal_length), label=r.species)
```

Builder compilation: `cls.` → `self.`, `cls(` → `RecordName(` substitution, NamedTuples with same class names as dataclasses, `torch.jit.script` on generated `Builder(nn.Module)`.

**Kotlin engine** uses `companion object { fun make() }` with nullable return for the same pattern.

Generator hard limit: `IFED_GENERATOR_LIMIT` env var (default 10000).

### Artifact Storage

Three backends behind `ArtifactStorageSpec` sealed class: `Gcs` (Google Cloud Storage), `Fs` (local filesystem), `Http` (HTTP API with signed URLs). Artifacts are referenced via `ArtifactReference(path, checksum)`.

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
- `prod` — Kubernetes/Helm (via `{service}/stgn/values.yaml` under `env:` key)

### Docker

- Dockerfiles live inside each service's project folder
- Every service container exposes port `8000` internally
- Host ports follow `5000X` (Docker) / `5500X` (local dev) convention

## Testing

Integration tests use `@Testcontainers` with Temporal server and GCS emulator. Tests spin up full service stacks (Driver, Assigner, Executor, AgentHive) and exercise end-to-end federated task flows.

Unit tests for activities use `runTest {}` coroutine scope with `InprocServerEngineFactory` and filesystem-backed artifact storage.

## Auxiliary
See @.claude/skills/project-conventions/SKILL.md for project conventions
