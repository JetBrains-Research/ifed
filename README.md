# IFED

**IFED** (Intelligent Federated Execution Driver) is a platform for training models on data that can never leave its source.

Some data cannot be centralized — it lives on user devices, in regulated stores, behind privacy policies, or at a scale where moving it is impractical. **Federated computation** flips the problem: the model travels to the data. Each agent runs a local computation on its private dataset and sends back only the result. The server aggregates those results into a new model and never sees the underlying records.

IFED makes this practical. You write a PyTorch model (or a Kotlin plan), describe how to combine partial results, and IFED handles the rest: distributing the model, scheduling iterations, aggregating updates, recovering from failures, shipping the final model back. Runs on Temporal-backed JVM services. Ships with a CLI for end-to-end task authoring.

## Features

### Training

- **[PyTorch models](docs/features/federated-averaging.md)** on federated data — classification, regression, and [reinforcement learning](docs/features/reinforcement-learning.md) for PPO, DPO, and DRPO with auto-detected frozen reference policies.
- **[Custom aggregation](docs/features/custom-aggregation.md)** in Kotlin or PyTorch — sample-weighted averages, medians, top-k, anything else when federated averaging is not enough.

### Datasets

- **[Multiple datasets per task](docs/features/multi-dataset.md)** wired by typed parameter on the model.
- **[Virtual datasets](docs/features/virtual-datasets.md)** derived on the fly — transformers (filter and reshape) and generators (synthesize from scratch) with persistent per-call state.

### Hardware

- **[GPU acceleration](docs/features/gpu.md)** — CUDA on Linux, MPS on macOS — same plan, one flag.

### Testing

- **Synthetic data sources** to feed simulated agents — **[inline values](docs/features/inline-values.md)** in YAML for unit-style tests, **[local or remote Parquet](docs/features/parquet.md)** for repeatable fixtures, **[safetensors](docs/features/safetensors.md)** for tensor-native columns, or the **[IFED datastore](docs/features/ifed-datastore.md)** backed by Chronicle Queue for production parity.
- **[Execution modes](docs/features/execution-modes.md)** — single-iteration smoke test (`ifed task test`), full local simulation with embedded Temporal and N simulated agents (`ifed task run`), or submission to a real cluster (`--server`).
- **[Agent log streaming](docs/features/error-reporting.md)** — agents stream their logs to Cloud Logging via `--share-log`, scoped per task; read them back with `ifed task logs <task-id>`.

For the complete capability index see [all features](docs/features/README.md).

## Tool ifed

`ifed` is the command-line tool for working with IFED — scaffold a new task from a template, run the plan's smoke test, drive a full local simulation, submit to a real cluster, view results, and stream agent logs. It is the only thing most users install.

```bash
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stable/install.sh | sh
```

Full command reference, channel selection, and version pinning: [tool documentation](docs/cli/README.md).

## Quick build

<<<<<<< HEAD
=======
### Upgrading the IFED Tool

To upgrade to the latest version:
```bash
ifed upgrade
```

To upgrade from a specific channel:
```bash
ifed upgrade --channel beta
```

To install a specific version (disables automatic update checks):
```bash
ifed upgrade --version 260320.a1b2c3d4
```

To re-enable automatic update checks, upgrade without `--version`:
```bash
ifed upgrade
```

To force a reinstall (even if already on the target version):
```bash
ifed upgrade --force
```

| Option              | Description                                        |
|---------------------|----------------------------------------------------|
| `--version, -V`     | Install a specific version (disables update checks) |
| `--channel, -c`     | Channel to upgrade from (default: `stable`)         |
| `--force, -f`       | Force reinstall even if already on target version   |

The tool automatically checks for updates on each run and notifies you if a new version is available. Pinning a specific version via `--version` disables these checks until you run `ifed upgrade` without `--version`.

Version history is recorded at `~/.ifed/version_history`.

### Using the IFED Tool

After installation, the `ifed` command will be available. The IFED tool is your primary interface for managing federated computation tasks, from creation through execution and monitoring.

#### Available Commands

The IFED tool provides the following commands:

| Command        | Description                                                       |
|----------------|-------------------------------------------------------------------|
| `server`       | Start a local IFED server (Driver + Assigner + embedded Temporal) |
| `agent`        | Start an agent (store can be a directory or datasets YAML file)   |
| `task kotlin`  | Create new Kotlin federated task (`kt` alias)                     |
| `task pytorch` | Create new PyTorch federated task (`pt` alias)                    |
| `task run`     | Run federated compute task with optional simulation               |
| `task test`    | Compile and run test() function from Kotlin files                 |
| `task status`  | Get federated compute task status                                 |
| `task logs`    | View agent logs for a task from Cloud Logging                     |
| `task wait`    | Wait for federated compute task result                            |
| `task view`    | View deserialized state from a binary protobuf file               |
| `data new`     | Generate dataset YAML template (Iris + SelfTest)                  |
| `data store`   | Create datastore from dataset YAML                                |
| `data list`    | List datasets in a store                                          |
| `data info`    | Show dataset version info                                         |
| `data read`    | Read and print dataset records                                    |
| `upgrade`      | Upgrade the IFED tool (latest or specific version/channel)        |

#### Starting a Local Server

The `server` command starts a standalone IFED server with embedded Temporal, Driver, and Assigner — no Docker or external services needed:

```bash
# Start server with auto-selected port
ifed server

# Start on a specific port
ifed server --port 8080

# Use a persistent working directory for artifacts
ifed server --work-dir ./my-server-data

# Enable debug logging
ifed server --debug
```

The server prints its URL on startup. Press Ctrl+C to stop. When no `--work-dir` is specified, a temp directory is used and cleaned up on exit.

| Option       | Default  | Description                               |
|--------------|----------|-------------------------------------------|
| `--port, -p` | auto     | HTTP server port (0 = auto-select)        |
| `--work-dir` | temp dir | Working directory for artifacts and state |
| `--debug`    | false    | Enable debug logging (stdout)             |

#### Starting an Agent

The `agent` command starts an agent that connects to a running server and executes federated tasks using a local datastore:

```bash
# Start agent with default settings
ifed agent http://localhost:8080 ./my-datastore

# Start agent using a datasets YAML file (creates a temporary datastore)
ifed agent http://localhost:8080 ./datasets.yaml

# Specify population and version
ifed agent http://localhost:8080 ./my-datastore --population /my/population --version 252.0.0

# Enable debug logging
ifed agent http://localhost:8080 ./my-datastore --debug
```

The agent polls the server for tasks and executes them locally. Press Ctrl+C to stop. When a YAML file is provided as the store, a temporary datastore is created and cleaned up on shutdown.

| Argument/Option | Default | Description                                                           |
|-----------------|---------|-----------------------------------------------------------------------|
| `server`        | —       | IFED server URL (e.g. `http://localhost:8080`)                        |
| `store`         | —       | Path to datastore directory or datasets YAML file (`.yaml`/`.yml`)    |
| `--population`  | `/`     | Population name                                           |
| `--version`     | `1.0.0` | Agent version                                             |
| `--debug`       | false   | Enable debug logging (stdout)                             |

##### Agent Log Sharing

Agents can share their task-scoped logs with the server for remote debugging. When enabled, log events emitted during task execution are batched and sent to the assigner, which re-emits them as structured JSON. In GCP deployments, these logs flow into Cloud Logging and can be queried with `ifed task logs`.

**Setup:**

1. Create a GCP API key in the [Google Cloud Console](https://console.cloud.google.com/apis/credentials) or via `gcloud`:
   ```bash
   gcloud services enable apikeys.googleapis.com --project <project-id>
   gcloud beta services api-keys create --display-name="ifed-agent-logs" --project <project-id>
   ```
   Copy the key string from the output.

2. Start the agent with log sharing enabled:
   ```bash
   # With API key authentication (required for deployed servers)
   ifed agent stgn ./my-store --share-log --share-log-key <gcp-api-key>

   # With DEBUG level forwarding (local console stays at INFO)
   ifed agent stgn ./my-store --share-log --share-log-key <gcp-api-key> --share-log-level DEBUG
   ```

   The key can also be set via `IFED_LOG_TOKEN` environment variable:
   ```bash
   export IFED_LOG_TOKEN=<gcp-api-key>
   ifed agent stgn ./my-store --share-log
   ```

| Flag                | Default | Description                                      |
|---------------------|---------|--------------------------------------------------|
| `--share-log`       | `false` | Enable sharing agent logs with the server        |
| `--share-log-key`   | —       | GCP API key for authentication                   |
| `--share-log-level` | `INFO`  | Minimum log level to share (TRACE/DEBUG/INFO/WARN/ERROR) |

`IFED_LOG_TOKEN` env var is used as the key when `--share-log-key` is not specified.

**Viewing logs:**

```bash
# View agent logs for a specific task
ifed task logs <task-id>

# Follow logs in real time
ifed task logs <task-id> --follow

# View last 30 minutes, limit to 50 entries
ifed task logs <task-id> --since 30m --limit 50
```

GCP project is auto-detected from `gcloud config`. Override with `--project <id>` or `GOOGLE_CLOUD_PROJECT` env var.

Logs can also be viewed in the [GCP Console](https://console.cloud.google.com/logs/query) with filter:
```
jsonPayload.logger_name="agent.logs" AND jsonPayload.taskId="<task-id>"
```

**How it works:** The agent attaches a Logback appender that captures log events during task execution (via MDC context). Events are buffered and sent as JSON batches to the assigner's `/assigner/v2/log:ingest` endpoint. The API gateway validates the GCP API key via a dedicated `oauth-apikey` forwardAuth service before forwarding to the assigner. The assigner re-emits each entry as structured JSON to its stdout, which flows into GCP Cloud Logging.

Log sharing is fire-and-forget — if the server is unreachable or rejects logs, the agent continues operating normally. Only logs emitted during task execution are forwarded (idle/polling logs are not). The agent's local console output is unaffected — when `--share-log-level` is lower than the console level, the console appender keeps its original level while the remote appender captures at the lower level.

#### Running Server + Agent Locally

A typical local workflow:

```bash
# 1. Create a datastore
ifed data store datastore.yaml

# 2. Start the server (in one terminal)
ifed server --port 8080

# 3. Start one or more agents (in other terminals)
ifed agent http://localhost:8080 ./my-store

# 4. Submit a task
ifed task run my-task --server http://localhost:8080
```

#### Creating Federated Tasks

Use `task kotlin` (or `task kt`) for Kotlin tasks, and `task pytorch` (or `task pt`) for PyTorch tasks:

```bash
# Create a Kotlin DSL task
ifed task kotlin my_task
ifed task kt my_task        # alias

# Create a PyTorch task
ifed task pytorch my_task
ifed task pt my_task         # alias
```

#### Running Federated Tasks

The `task run` command executes a federated task in either simulation or remote mode:

```bash
# Run in simulation mode (default - starts local Temporal and agents)
ifed task run my_task

# Run with local driver endpoint (envvars needed for signed urls to work)
STORAGE_TYPE=http \
STORAGE_HTTP_ENDPOINT=http://localhost:50003 \
ifed task run my_task --server http://localhost:50004

# Run with staging driver endpoint
ifed task run my_task --server https://stgn.ifed.jbf.app

# Save results to specific location
ifed task run my_task --out ./results/my_task.state

# Run without waiting for completion
ifed task run my_task --no-wait

# Keep temporary files in simulation mode
ifed task run my_task --no-cleanup
```

#### Testing Your Plan

Before running the full federated task, you can test your Plan.kt implementation:

```bash
# Run the test() function from Plan.kt
ifed task test my_task
```

This compiles the Kotlin code and executes the `test()` function defined in your plan, allowing you to verify your logic locally.

#### Monitoring Task Execution

Track the status of running tasks:

```bash
# Get task status by ID
ifed task status <task-id> --server http://localhost:50004
```

Wait for task completion and download results:

```bash
# Wait for task and save result
ifed task wait <task-id> --server http://localhost:50004 --out result.state
```

#### Viewing Results

Inspect the deserialized state after task completion:

```bash
# View the final state
ifed task view my_task ./results/my_task.state
```

The view command deserializes the binary protobuf state file and displays it in a human-readable format using the plan's view logic.

#### Task Configuration

##### task.yaml Parameters

| Parameter          | Type   | Default   | Description                                               |
|--------------------|--------|-----------|-----------------------------------------------------------|
| `population`       | string | "/"       | Population URI (e.g., `/jetbrains/nightly/intellij_idea`) |
| `cardinality`      | int    | 2         | Number of agents to assign per iteration                  |
| `iterations`       | int    | 2         | Number of iterations to run                               |
| `version`          | string | "*"       | Agent version requirement (see examples below)            |
| `init`             | path   | from plan | Initial state file path                                   |
| `dataAvailability` | list   | from plan | Dataset requirements (version optional, see below)        |
| `assignSeparation` | object | -         | Controls agent re-assignment frequency                    |
| `require.gpu`      | bool   | null      | Device selection: `true` = force GPU, `false` = force CPU, omit = auto-detect |

**Version Examples:**
```yaml
# Accept any version (default)
version: "*"

# Exact version match
version: "251.0.0"

# Version range
version: "251.0.0..252.99999.0"

# Specific build
version: "252.892.409"
```

**Data Availability Examples:**
```yaml
# Multiple datasets with different requirements
dataAvailability:
  - dataset: "TrainingData"
    minCount: 10          # Need at least 10 samples
  - dataset: "ValidationData"
    minCount: 5           # Need at least 5 samples
  - dataset: "TestData"
    minCount: 3           # Need at least 3 samples

# Explicit version pinning
dataAvailability:
  - dataset: "UserActions"
    version: "abc123"
    minCount: 20

# Omit version to auto-match by field schema (see below)
dataAvailability:
  - dataset: "UserActions"
    minCount: 20
```

**Automatic Version Resolution:**

When `version` is omitted from a `dataAvailability` entry (or when `dataAvailability` is omitted entirely), the system automatically resolves compatible dataset versions using field-set matching:

1. The plan's `federate` function declares typed data classes as parameters (e.g., `userActions: Sequence<UserAction>`). The field names and types are extracted from these data classes.
2. Each dataset version stores its field schema (name → type mapping) in metadata when written via the Typed Dataset API.
3. At runtime, the agent finds all versions of the named dataset whose stored schema contains **all** fields required by the plan. Extra fields in the dataset are ignored.
4. Data from all matching versions is **concatenated** into a single sequence passed to `federate`.
5. The `minCount` threshold is checked against the **total** record count across all matching versions.

If no `dataAvailability` is specified in `task.yaml`, it is inferred from the plan: each dataset parameter becomes a policy with `version: null` and `minCount: 1`.

**Complete task.yaml Example:**
```yaml
population: /jetbrains/nightly/intellij_idea
cardinality: 10
iterations: 5
version: "252.0.0..253.0.0"
dataAvailability:
  - dataset: "UserActions"
    minCount: 20
  - dataset: "ErrorLogs"
    minCount: 10
assignSeparation:
  iterationDelta: 2    # Agent can only participate every 3rd iteration
```

##### simulation.yaml Configuration

| Parameter            | Type   | Required    | Description                                                    |
|----------------------|--------|-------------|----------------------------------------------------------------|
| `datasets`           | list   | yes         | List of dataset configurations for the agent                   |
| `datasets[].name`    | string | yes         | Dataset identifier                                             |
| `datasets[].schema`  | map    | yes         | Field name → type mapping (`int32`, `float32`, `int64`, etc.)  |
| `datasets[].values`  | list   | conditional | Inline data samples (one of: `values`, `path`, `url`)          |
| `datasets[].path`    | string | conditional | Path to local dataset file (safetensors, parquet)              |
| `datasets[].url`     | string | conditional | URL to remote dataset file                                     |
| `datasets[].format`  | string | no          | `safetensors`, `parquet`, or `ifed` (auto-detected from extension) |
| `instances`          | int    | no          | Number of agents to spawn from this spec (default: 1)          |
| `split`              | bool   | no          | Partition records across instances (default: false)             |
| `version`            | string | no          | Agent version (default: "1.0.0")                               |
| `population`         | string | no          | Population identifier (default: "/")                           |

**Agent Dataset Examples:**
```yaml
# Two agents with inline data, split across instances
- datasets:
    - name: Iris
      schema: { sepal_length: float32, sepal_width: float32, species: int64 }
      values:
        - { sepal_length: 5.1, sepal_width: 3.5, species: 0 }
        - { sepal_length: 7.0, sepal_width: 3.2, species: 1 }
  split: true
  instances: 2

# Agent with remote dataset
- datasets:
    - name: Iris
      schema: { sepal_length: float32, sepal_width: float32, species: int64 }
      url: 'https://example.com/iris.parquet'
  instances: 2
```

#### Kotlin Plan (Plan.kt)

A Kotlin plan defines the federated computation as a set of pure functions operating on typed data classes. The plan follows the dataflow:

```
init() → ServerState → prepare() → (AgentState, InterState)
                                          │
                                    federate() on each agent (with local data)
                                          │
                                    aggregate() → AggrState
                                          │
                              finalize(AggrState, InterState) → ServerState'
```

##### Required Functions

| Function    | Signature                                         | Description                                                                             |
|-------------|---------------------------------------------------|-----------------------------------------------------------------------------------------|
| `init`      | `() → ServerState`                                | Creates the initial server state (skipped if `--in` or `init` in task.yaml is provided) |
| `prepare`   | `(ServerState) → Pair<AgentState, InterState>`    | Splits server state into per-agent state and intermediate state                         |
| `federate`  | `(AgentState, Sequence<DataRecord>) → AgentState` | Runs on each agent with local dataset; returns updated agent state                      |
| `aggregate` | `(Sequence<AgentState>) → AggrState`              | Combines all agent results into a single aggregated state                               |
| `finalize`  | `(AggrState, InterState) → ServerState`           | Merges aggregated and intermediate states into next iteration's server state            |

##### Optional Functions

| Function | Signature   | Description                               |
|----------|-------------|-------------------------------------------|
| `test`   | `() → Unit` | Smoke test executed by `ifed test <task>` |

##### State Types

Define data classes for each stage. Class names can be arbitrary, you can even use the same class for multiple stages:

```kotlin
data class ServerState(val weights: List<Double>, val round: Int)
data class AgentState(val gradients: List<Double>)
data class InterState(val learningRate: Double)
data class AggrState(val avgGradients: List<Double>)
```

##### Dataset Records

Dataset records are data classes following the `<Name>Record` naming convention. The dataset name is inferred by stripping the `Record` suffix:

```kotlin
// SelfTestRecord → dataset "SelfTest"
data class SelfTestRecord(val count: Int)

// TrainRecord → dataset "Train", ValRecord → dataset "Val"
data class TrainRecord(val features: List<Double>)
data class ValRecord(val score: Double)
```

Dataset names must be **PascalCase** (start with uppercase letter).

##### Virtual Datasets

Virtual datasets use `companion object { fun make() }` to transform or generate data. Return `null` to filter (transformers) or stop generating (generators). Use companion state for counters:

```kotlin
// Transformer: make() takes another record type, returns nullable
data class NormalizedRecord(val feature: Double, val label: Int) {
  companion object {
    fun make(record: SelfTestRecord): NormalizedRecord? {
      if (record.count < 0) return null  // filter
      return NormalizedRecord(feature = record.count * 2.0, label = record.count)
    }
  }
}

// Generator: no-arg make(), returns nullable
data class SyntheticRecord(val x: Float) {
  companion object {
    var counter = 0
    fun make(): SyntheticRecord? {
      if (counter >= 100) return null  // stop
      counter++
      return SyntheticRecord(x = kotlin.random.Random.nextFloat())
    }
  }
}
```

Generator hard limit: `IFED_GENERATOR_LIMIT` env var (default: 10000).

##### Example

```kotlin
data class ServerState(val totalCount: Int)
data class AgentState(val localCount: Int)
data class InterState(val interCount: Int)
data class AggrState(val aggCount: Int)
data class SelfTestRecord(val count: Int)

fun init() = ServerState(0)

fun prepare(serverState: ServerState) =
  AgentState(serverState.totalCount / 2) to InterState(serverState.totalCount)

fun federate(state: AgentState, data: Sequence<SelfTestRecord>) =
  AgentState(state.localCount + data.sumOf { it.count })

fun aggregate(agentStates: Sequence<AgentState>) =
  AggrState(agentStates.sumOf { it.localCount })

fun finalize(aggrState: AggrState, interState: InterState) =
  ServerState(aggrState.aggCount + interState.interCount)

fun test() {
  val s = init()
  val (a, i) = prepare(s)
  val a1 = federate(a, sequenceOf(SelfTestRecord(1), SelfTestRecord(2)))
  val a2 = federate(a, sequenceOf(SelfTestRecord(10), SelfTestRecord(20)))
  val agg = aggregate(sequenceOf(a1, a2))
  val result = finalize(agg, i)
  println("Result: $result")  // ServerState(totalCount=33)
}
```

> **Tip:** Anything you write to stdout during simulation (e.g. `println("<message>")`) is forwarded to your terminal. The historic `#`-prefix convention still works — it's now just a stylistic marker, not a requirement.

##### Kotlin Task Directory Structure

```
my_kotlin_task/
├── task.yaml             # Task configuration
├── simulation.yaml       # Simulation agents config
├── Plan.kt               # Kotlin DSL plan
├── type                  # Engine type marker (contains "KOTLIN")
└── runs/
    └── <run-id>/
        ├── plan.jar      # Compiled plan
        └── <task-id>.state  # Result state
```

#### PyTorch Plan (plan.py)

A PyTorch plan defines a neural network model and server-side federated callbacks. Agent-side training runs in a C++ libtorch sandbox for performance and isolation.

##### Model Definition

Define exactly one `nn.Module` subclass. It must be [TorchScript-compatible](https://pytorch.org/docs/stable/jit.html):

```python
import torch
import torch.nn as nn

class MyModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(28 * 28, 128)
    self.fc2 = nn.Linear(128, 10)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    x = x.view(x.size(0), -1)
    x = torch.relu(self.fc1(x))
    return self.fc2(x)

  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, target)
```

##### Training Configuration

Training configuration is defined in `plan.py` via the `federate_config()` function, co-located with the model:

```python
from ifed import field, FederateConfig, Optimizer

@dataclass
class MnistRecord:
  image: torch.Tensor = field()
  label: int = field()

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[MnistRecord.image],
    target=MnistRecord.label,
    optimizer=Optimizer.Sgd(lr=0.01, momentum=0.9),
    local_epochs=1,
    batch_size=32,
  )
```

The loss function is defined as a method on the model class (see [Loss Function](#loss-function) below).

##### Dataset Records

Dataset records are `@dataclass` classes using the `<Name>Record` naming convention with `field()` descriptors. The dataset name is inferred by stripping the `Record` suffix:

```python
from ifed import field

@dataclass
class IrisRecord:           # → dataset "Iris"
  sepal_length: torch.Tensor = field()
  species: int = field()
```

Dataset names must be **PascalCase** (start with uppercase letter).

##### Virtual Datasets

Virtual datasets use `@classmethod make()` to transform or generate data. Return `None` to filter (transformers) or stop generating (generators). Use `cls.xxx` for state across calls:

```python
# Transformer: make() takes another record type, returns Optional
@dataclass
class NormalizedRecord:
  feature: torch.Tensor = field()
  label: int = field()
  accepted: int = 0  # state: persists across make() calls

  @classmethod
  def make(cls, record: IrisRecord) -> "Optional[NormalizedRecord]":
    if record.sepal_length.item() < 0:
      return None  # filter out this record
    cls.accepted += 1
    return cls(feature=torch.relu(record.sepal_length), label=record.species)

# Generator: make() with no record arg, returns Optional
@dataclass
class SyntheticRecord:
  x: torch.Tensor = field()
  counter: int = 0    # state
  limit: int = 200    # state

  @classmethod
  def make(cls) -> "Optional[SyntheticRecord]":
    if cls.counter >= cls.limit:
      return None  # stop generating
    cls.counter += 1
    return cls(x=torch.randn(4))
```

Generator hard limit: `IFED_GENERATOR_LIMIT` env var (default: 10000).

##### FederateConfig Reference

| Field         | Type               | Description                                               |
|---------------|--------------------|-----------------------------------------------------------|
| `inputs`      | `list[Field]`      | Input fields (accessed as `RecordClass.field_name`)       |
| `target`      | `Field`            | Target field for loss computation                         |
| `optimizer`   | `Optimizer.*`      | `Optimizer.Sgd(lr, momentum, weight_decay)`, `Optimizer.Adam(lr, beta1, beta2, weight_decay)`, `Optimizer.AdamW(...)` |
| `local_epochs`| `int`              | Local training epochs per iteration (default: 1)         |
| `batch_size`  | `int`              | Mini-batch size (default: 32)                            |

##### GPU Support

PyTorch tasks support GPU execution via **CUDA** (Linux) and **MPS/Metal** (macOS Apple Silicon). GPU availability is detected automatically at agent startup by running a real forward+backward pass on the GPU device during diagnostics.

| Platform | Backend | Setup required |
|----------|---------|----------------|
| Linux x86_64 | CUDA 12.4 | `IFED_ALLOW_PYTORCH_CUDA=true` (downloads CUDA libtorch) |
| macOS arm64 | MPS (Metal) | None (standard libtorch includes MPS) |

**Device selection** is controlled via `require.gpu` in `task.yaml`:

```yaml
# Force GPU execution (CUDA on Linux, MPS on macOS; fails if unavailable)
require:
  gpu: true

# Force CPU execution (even on GPU-capable agents)
require:
  gpu: false

# Auto-detect: use GPU if available, fallback to CPU (default)
# Just omit require.gpu
```

**Linux agent setup:** Set `IFED_ALLOW_PYTORCH_CUDA=true` to download the CUDA-enabled libtorch variant. Without this, Linux agents always use CPU-only libtorch.

```bash
# Start Linux agent with GPU support enabled
IFED_ALLOW_PYTORCH_CUDA=true ifed agent http://localhost:8080 ./my-datastore
```

macOS agents detect and use MPS automatically — no environment variable needed.

**Build variants** for the native bridge:

```bash
# CPU build (default)
./engine/pytorch/agent/deploy.sh linux-x86_64

# CUDA 12.4 build
./engine/pytorch/agent/deploy.sh linux-x86_64 --variant cuda
```

##### Loss Function

The loss function is defined as a `loss` method on your model class. The method receives the model's forward output and the target tensor, and must return a scalar loss tensor. No decorator needed — `@torch.jit.export` is added automatically at compile time.

Common patterns:

```python
class MyModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    return self.fc2(torch.relu(self.fc1(x)))

  # Classification loss
  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.cross_entropy(output, target)
```

```python
  # Regression loss (MSE)
  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.mse_loss(output.squeeze(), target.float())
```

```python
  # Binary classification loss
  def loss(self, output: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    return torch.nn.functional.binary_cross_entropy_with_logits(output.squeeze(), target.float())
```

The `loss` method can also access model internals for custom logic (e.g., regularization):

```python
class MyModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.encoder = nn.Linear(784, 128)
    self.head = nn.Linear(128, 10)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    x = x.view(x.size(0), -1)
    return self.head(torch.relu(self.encoder(x)))

  def loss(self, x: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    """Custom loss with L1 regularization on encoder weights."""
    x = x.view(x.size(0), -1)
    hidden = torch.relu(self.encoder(x))
    output = self.head(hidden)
    ce = torch.nn.functional.cross_entropy(output, target.to(torch.int64))
    l1 = self.encoder.weight.abs().mean()
    return ce + 0.001 * l1
```

##### Server-Side Callbacks

Server-side logic runs in embedded CPython. States use `@dataclass` for `ServerState` and `InterState`, and `NewType` over `dict[str, Tensor]` for `AgentState` and `AggrState`:

| Function    | Signature                                           | Description                                               |
|-------------|-----------------------------------------------------|-----------------------------------------------------------|
| `init`      | `() → ServerState`                                  | Return initial server state                               |
| `prepare`   | `(ServerState) → tuple[AgentState, InterState]`     | Split server state into agent and inter states            |
| `aggregate` | `(list[AgentState]) → AggrState`                    | Combine agent contributions (e.g., FedAvg)                |
| `finalize`  | `(AggrState, InterState) → ServerState`             | Merge into next iteration's server state                  |
| `federate_config` | `() → FederateConfig`                         | Declare training configuration                            |
| `test`      | `() → None`                                         | Optional smoke test for `ifed test`                       |

```python
from dataclasses import dataclass
from typing import NewType

AgentState = NewType("AgentState", dict[str, torch.Tensor])
AggrState = NewType("AggrState", dict[str, torch.Tensor])

@dataclass
class ServerState:
  model_params: dict[str, torch.Tensor]
  round: int

@dataclass
class InterState:
  round: int

def init() -> ServerState:
  model = MyModel()
  return ServerState(model_params=dict(model.state_dict()), round=0)

def prepare(server_state: ServerState) -> tuple[AgentState, InterState]:
  return AgentState(server_state.model_params), InterState(round=server_state.round)

def aggregate(agent_states: list[AgentState]) -> AggrState:
  return AggrState({
    key: torch.stack([s[key] for s in agent_states]).mean(dim=0)
    for key in agent_states[0]
  })

def finalize(aggr_state: AggrState, inter_state: InterState) -> ServerState:
  return ServerState(model_params=dict(aggr_state), round=inter_state.round + 1)
```

> **Tip:** Anything you write to stdout during simulation (e.g. `print("<message>")`) is forwarded to your terminal. Works in server callbacks, in `forward`/`loss`/`preprocess` (TorchScript-compiled, emitted from the C++ training loop), and in Dataset `make()` builders.

##### PyTorch Task Directory Structure

```
my_pytorch_task/
├── task.yaml             # Task configuration
├── simulation.yaml       # Simulation agents config
├── plan.py               # Model + server callbacks
├── pyproject.toml        # Python dependencies (for IDE support)
├── type                  # Engine type marker (contains "PYTORCH")
└── runs/
    └── <run-id>/
        ├── plan.ptplan   # Compiled plan bundle
        └── <task-id>.state  # Result state
```

#### Environment Variables

| Variable                   | Default | Description                                              |
|----------------------------|---------|----------------------------------------------------------|
| `IFED_ALLOW_PYTORCH_CUDA`   | `false` | Enable CUDA libtorch variant download on Linux (not needed on macOS) |
| `IFED_GENERATOR_LIMIT`     | `10000` | Maximum records a virtual dataset generator can produce  |
| `LIBTORCH_VARIANT`         | `cpu`   | Build-time: `cpu` or `cuda` (CUDA 12.4) libtorch variant |

#### Environment Configuration

When running in simulation mode, IFED automatically:
1. Starts an embedded Temporal server
2. Launches local services (Driver, Assigner, Executor)
3. Spawns simulated agents based on `simulation.yaml`
4. Manages artifact storage locally

When using `--server` flag, the tool connects to external services and expects them to be already running.

---

## Architecture

### Bird's Eye View

![Architecture Diagram](docs/images/arch.jpg)

#### Core Components

- **Driver** – starts tasks and iterations, drives the task lifecycle, and reports results to the data scientists host
- **Assigner** – assigns tasks to agents and maintains agent sessions during interactions
- **Executor** – executes operations on various engines (e.g., TFF): aggregates, prepares, finalizes
- **Engine** – abstraction layer over underlying computation engines (TFF, JSON, etc.)
- **Temporal** – distributed coordination service for workflow orchestration; dispatches workflows and activities
- **Artifact Storage** – stores artifacts (plans, states) produced by the executor and agents
- **Tool** – command-line interface for working with tasks: creating, waiting, monitoring, etc.

### Iteration Dataflow

![Iteration Dataflow](docs/images/dataflow.jpg)

---

## Development

### Quick Start with IntelliJ IDEA
1. Install Gradle, then run at the repo root:
   ```bash
   gradle wrapper
   ```

2. Build the Tool:
   ```bash
   ./gradlew :tool:shadowJar
   ```

3. Run all services in Docker:
   - Cleanup Docker containers: `Cleanup [docker]`
   - Execute all the services in docker: `All [docker]`

4. Create a task:
   ```bash
   java -jar tool/build/libs/tool-1.0.0-all.jar task kotlin .tmp/mytask
   ```

5. Run the task:
   ```bash
   java -jar tool/build/libs/tool-1.0.0-all.jar task run .tmp/mytask --server http://localhost:50004 --out .tmp/mytask/result.state
   ```
6. View the task result:
   ```bash
   java -jar tool/build/libs/tool-1.0.0-all.jar task view .tmp/mytask .tmp/mytask/result.state
   ```

7. Access the Temporal UI:
   - Open [Temporal UI](https://localhost:50007) (HTTPS)
   - Your browser will show a security warning due to self-signed certificates
   - Accept the certificate to proceed

### Build

**Build all services (without tests):**
>>>>>>> df5bc345 (better tracing)
```bash
./gradlew build -x test
./gradlew :tool:shadowJar
```

Full development workflow: [build guide](docs/dev/build.md), [contributing guide](docs/contributing/README.md).
