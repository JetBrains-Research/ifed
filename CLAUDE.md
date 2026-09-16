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
| Meter            | 15007   | 55008     |
| Temporal UI      | -       | 55007     |
| API Gateway      | 15080   | -         |
| Prometheus       | 15090   | -         |
| Grafana          | 15080/grafana | -   |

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
- **Tool** (`tool/`) — CLI (`ifed task {kotlin,pytorch,run,play,status,logs}`, `ifed data {new,store,list,info,read}`, `ifed {agent,browse,server,upgrade}`)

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

Engine types: `KOTLIN` (Kotlin DSL via reflection + dynamic protobuf serialization), `PYTORCH` (PyTorch via TorchScript + libtorch C++ bridge).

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
runtime, the venv is probed (`PythonRuntimeProbe`) to discover the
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

`ifed.Tokenizer.from_file(path, max_len)` (in `__init__`) + `StringColumn.tokenize(tok, add_special_tokens=True)` (in `source()`) → `(input_ids, attention_mask)`, both `[N, max_len]` int64 (`input_ids` pad-filled with `pad_id()`, `attention_mask` 1/0 HF convention). Accessors: `vocab_size()`, `pad_id()`, `token_to_id(str)` (−1 if absent) — no `cls_id`/`sep_id`/`unk_id`. Native HF `tokenizers` via Rust C FFI bound in the agent bridge (CMake FetchContent + cargo, linked `--whole-archive`/`-force_load`) — no Python at training time. The `tokenizer.json` is baked into `model.pt` via the `torch.classes.ifed.Tokenizer` custom-class `def_pickle` (no separate artifact, no catalog dep). Build now needs a Rust toolchain (bridge Dockerfiles include it). Example: `examples/pytorch-text-classification/`. In `build_train` a tokenizer is ordinary source state: `source=` takes a Dataset class, a free `source(data: MyDataset) -> Rows` function, or an `ifed.Source` **instance** whose `forward` is that function, installed as the `self.src` submodule behind a `from_obj: Final[bool]` branch — so the tokenizer (or vocab, lookup table, buffer) it holds is baked into `model.pt` and travels to every agent. `ifed.Source` is a real base class (`class Source(torch.nn.Module)`, adding nothing) and `source=` requires it: a module subclassing `nn.Module` directly is refused with a message naming `ifed.Source`, checked in `_source_module` after the `source is net` and ScriptModule tests so those keep their own messages. `SourceFn` is `Callable[..., Rows]` -- the spelled-out `_Source1/2/3` arity aliases are gone with the cap. `tokenizer=`, `features_emb=`/`EmbNames`, `_IfedShim` and auto-tokenization of `String()` fields are gone; a text plan writes its own `forward` and names its own columns. `source` is generated, not a fixed template: `_source_template(count, kind)` writes `def source(self, d0: "_IFED_D0", ...)` at the arity the plan needs, with one read — `d0.tensors()` for a Dataset class, `self.src(d0, ...)` for a source object, the injected `_IFED_USER_SOURCE(d0, ...)` for a function — and `_define` registers that text under a digest of itself through `_codegen.define_module`, so equal shapes share one module while `_install` still clones per plan. A source module's datasets come off `type(source).forward`'s annotations (`_source_datasets(..., skip_self=True)`), at any count: there is no dataset cap. `_template_dump` keeps only the `net.*` keys of `dump_params()`, so the `self.src` subtree cannot reach the wire even if something flips it trainable at runtime (a module passed as `source=` *and* registered under `net=` dumps as `net.sub.*` and does travel -- `_source_module` guards only `source is net`); `source=` still refuses a `requires_grad` parameter (the filter drops it, so `load_params` fails round 2 naming `'src.w'`; the message points at `net=`), a `ScriptModule`/traced module, `source is net`, a plain `nn.Module` that does not subclass `ifed.Source`, no `forward` at all (`type(source).forward is nn.Module.forward`, which is also what a method named `source()` looks like, and is what keeps torch's `_forward_unimplemented` out of the message), a `forward` not returning `Dict[str, torch.Tensor]`, and a `forward` annotating no Dataset; the same refusal runs a second time inside the generated `__init__`, because the caller still holds the module by reference, so a `requires_grad_(True)` applied after build is caught at `plan.model()`/`plan.loss` time instead of on the wire; frozen params and buffers are allowed, and `builder/local.py` deepcopies `self.src` so `plan.loss` cannot eval-mode or device-pin the caller's own source. `source()` always runs under eval + no-grad (`training_loop.cpp:122-124`, `local.py:75`), and a source's tensor state is CPU-only in practice — both paths `.to(device)` before running `source()` over CPU views (#321). `build_train` fills the two shapes a stock `nn.Module` has and no others: any number of parameters are bound to the columns of exactly their own names (`_named_forward_template` generates `return self.net(data['a'], data['b'])` at the net's own arity) (`_column_for` and its `<field>_<param>` suffix rule are gone), and a lone parameter gets the cat'd float tensor instead — so an off-the-shelf `forward(input_ids, attention_mask)` runs unwrapped over a source that returns those two keys. Binding fills from the front and stops at the first unmatched parameter, which keeps its default, only when `source=` is a Dataset class; over a written source every parameter is bound by its own name unchecked, so an optional parameter the source does not supply binds too and fails when it is read. A lone parameter is likewise only name-bound when `source=` is a Dataset class, since a written source's keys are unknowable — over a written source a lone parameter naming a numeric field is refused at build time and any other is the cat'd tensor, so a one-input net is not expressible there, and the error prescribes a second parameter the body may ignore, `features=` being a way out for float columns only (the cat'd tensor is `.float()`, so int64 ids named there reach `nn.Embedding` as floats and fail mid-training). A gap in the middle, a parameter reading `target=`, and `features=` alongside the named shape all raise. `forward(self, data: Dict[str, torch.Tensor])` is `FederatedModel`'s own contract, not a builder shape — `build_train` refuses it (hand-written plans are unaffected). `net=` also takes an already-traced module, which is the only way in for a model `torch.jit.script` rejects (`**kwargs`, HF classes): the names and defaults come off `net.forward.schema` instead of `inspect.signature`, `_net_name` recovers the original class name from the schema's self type, and a `Tuple[...]` return installs a `_first` forward template that reads element 0 (a `Dict[...]` return raises, pointing at `return_dict=False`).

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
- `LIBTORCH_VARIANT` — Gradle property or env var for build system: `"cpu"` (default) or `"cuda"` (CUDA 12.6)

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

### CLI server selection

`ServerAliases.kt` owns target resolution. `DEFAULT_SERVER = "prod"`, so every command with a
`-s`/`--server` option (`BaseCommand` subclasses, `BrowseCmd`, `AgentCmd`, `TaskRunCmd`) targets
`https://ifed.jbf.app` when the option is omitted. `browse` and `agent` take the server as an
option, not a positional; `agent`'s only positional is the datastore path. `stgn` is the other
remote alias; `dev`/`docker` point at a local stack and `resolveServer` rejects them unless
`IFED_DEV_MODE=1`. `SIMULATION = "simulation"` is not a `ServerTarget`: `TaskRunCmd` maps it to a
null target and builds a `SimulationEnvironment` instead, and `resolveServer` rejects it with
`'simulation' runs a local stack and is only supported by 'ifed task run'`. `--resume` requires a
remote target. Scaffolded projects wire `simulate` to `ifed task run . --server simulation`.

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
