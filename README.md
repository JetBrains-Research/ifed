# IFED Services

## What is Federated Computing?

Federated computing enables collaborative computation across distributed data sources without centralizing the data. Instead of moving data to a central server, the computation moves to where the data resides. This approach preserves data privacy and reduces bandwidth requirements while still allowing for collective insights and model training across multiple participants.

## The IFED Solution

IFED (Intelligent Federated Execution Driver) is a robust platform that orchestrates federated computations through:

- **Iterative Processing**: Tasks run through multiple iterations where agents compute locally and contribute results that get aggregated centrally
- **Flexible Agent Assignment**: Dynamic matching of agents to tasks based on data availability, version compatibility, and participation policies
- **Multiple Computation Engines**: Support for different execution backends (Kotlin DSL and PyTorch)
- **Temporal Orchestration**: Built on Temporal workflows for reliable, fault-tolerant distributed execution
- **Privacy-Preserving Architecture**: Agents process their local data and only share computed results (states), never raw data

The platform follows prepare → federate → aggregate → finalize cycle in each iteration, where:
1. **Prepare**: Server state is transformed into agent-specific states
2. **Federate**: Agents perform local computations on their private datasets
3. **Aggregate**: Agent contributions are combined into a new server state
4. **Finalize**: The aggregated state is processed to produce the next iteration's starting point

---
## Installation

### Getting the IFED Tool

```bash
curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/stable/install.sh | sh
```

To install from a specific channel:
```bash
IFED_CHANNEL=beta curl -fsSL https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/beta/install.sh | sh
```

The installation script automatically fetches and installs the latest version from the given channel.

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

# Truncate to last N records (Unix `tail` semantics)
dataAvailability:
  - dataset: "UserActions"
    minCount: 20
    slice: 100            # use only the last 100 records, even if more exist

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

`slice` is validated at task creation: it must be a positive integer and `>= minCount`.
**`slice` applies to physical datasets only.** Builders see whatever their source
(physical) dataset provides — to limit a builder's input, slice the source dataset.
Generators (no base dataset) stop based on their own `make()` returning `None` and
the `IFED_GENERATOR_LIMIT` env var (default 10000). Specifying `slice` on a builder
or generator dataset is rejected by the tool.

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

> **Tip:** Use `println("#<message>")` in any function to see trace output during simulation.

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
```bash
./gradlew build -x test
```
### Deploy

**Prerequisites:**
- Repository must have no uncommitted changes (deployment will fail otherwise)

**Deployment process:**
```bash
# Deploy to the stable channel (default)
./tool/deploy.sh

# Deploy to a custom channel
./tool/deploy.sh beta
```

This will:
1. Download the Gradle wrapper jar if missing
2. Build the tool package
3. Upload to `https://packages.jetbrains.team/files/p/fed/fedor/ifed/tool/{channel}/{version}/`
4. Update `latest.txt` in the channel to point to the new version

Versions use `YYMMDD.hash` format (e.g., `260320.a1b2c3d4`) — date of build + 8-char SHA256 of the JAR.

### Publishing Agent SDK to Maven Repository

The IFED agent SDK and its dependencies can be published to a Maven repository for consumption by external projects.

**Configuration:**

Maven publishing is configured in `agent/core/build.gradle.kts` and automatically includes all transitive project dependencies. The configuration publishes to JetBrains Space and requires credentials via environment variables or Gradle properties:

```bash
# Via environment variables
export SPACE_MAVEN_USERNAME="your-username"
export SPACE_MAVEN_PASSWORD="your-password"

# Or via gradle.properties
space.maven.username=your-username
space.maven.password=your-password
```

To publish to the IntelliJ repository, the credentials provided must be for a Space application with write access to the IntelliJ repository.

**Publishing:**

```bash
# Publish all agent modules
./gradlew publish
```

### Typed Dataset API

Agents push local data to typed datasets, which are then used during federated computation tasks.

#### 1. Define a record class

Annotate a data class with `@Dataset`. The `name` identifies the dataset on disk. Optional retention limits control how much data is kept.

```kotlin
import org.jetbrains.ifed.dataset.api.Dataset

@Dataset(name = "UserActions")
data class UserAction(
  val action: String,
  val count: Int,
  val timestamp: Long,
)
```

`@Dataset` parameters:

| Parameter      | Type   | Default | Description                                           |
|----------------|--------|---------|-------------------------------------------------------|
| `name`         | string | —       | Dataset name (used as directory name on disk)         |
| `maxSizeBytes` | long   | -1      | Max total size on disk (-1 = use global default)      |
| `maxAgeHours`  | long   | -1      | Max age of records in hours (-1 = use global default) |

#### 2. Open a dataset and write records

Call `agent.dataset<T>()` to get a `TypedDatasetWriter<T>`. The schema version is computed automatically from field names and types.

```kotlin
val dataset = agent.dataset<UserAction>()

dataset.write(UserAction(action = "click", count = 5, timestamp = System.currentTimeMillis()))
dataset.write(UserAction(action = "scroll", count = 12, timestamp = System.currentTimeMillis()))
```

The dataset is reusable — call `write()` as many times as needed. Retention policies are applied automatically in the background.

#### 3. Reference the dataset in a federated plan

In your `Plan.kt`, declare a matching record class following the `<Name>Record` convention and use it as a parameter in the `federate` function. The dataset name is inferred from the record class name (strip `Record` suffix):

```kotlin
data class ServerState(val weights: List<Double>)
data class UserActionsRecord(val action: String, val count: Int, val timestamp: Long)

fun federate(state: ServerState, data: Sequence<UserActionsRecord>): ServerState {
  val totalClicks = data.filter { it.action == "click" }.sumOf { it.count }
  return ServerState(state.weights.map { it + totalClicks })
}
```

`UserActionsRecord` → dataset name `UserActions`, matching the `@Dataset(name = "UserActions")` annotation. Field names and types are validated at runtime — missing required fields produce a suggestion; type mismatches produce a clear error. Extra fields in the dataset are ignored, and fields with default values are optional.

### Metrics
Service logs: [staging](https://cloudlogging.app.goo.gl/3yDX9AhbQQpWXDPG8)

### Conventions

#### Environment types
1. All the services that run in docker AND communicate inside the docker local network belong to the `docker` environment.
2. All the services that are built and run locally OR run from docker but communicate with external services belong to the `dev` environment.

![Dev/Docker topology scheme](docs/images/topology.jpg)

#### Configuration

1. **Local development (Docker):** Services use `config.docker.env` files in their directory.
2. **Staging/Production:** Services use Helm values in `{service}/stgn/values.yaml` under the `env:` key.
3. **Infrastructure (Terraform):** Variables are in `infra/stgn/config.tfvars`. Sensitive values (OAuth credentials) are managed via `gcloud secrets` — see the [Infrastructure](#infrastructure-terraform) section.

#### Module Structure

1. **Modules form a tree; source files are placed in leaves only.**

   Example:
   ```
   ifed
   ├─ executor
   │  ├─ api
   │  │  └─ src
   │  ├─ core
   │  │  │  └─ src
   │  └─ server
   │     └─ src
   ```

2. **Package names are the same as the path to the folder from the root, prefixed by the project package prefix.**

   Example: `executor/service/api` classes have package `jetbrains.org.ifed.executor.service.api`

3. **Proto-messages always have package suffix `proto`.**

   Example: `jetbrains.org.ifed.executor.service.api.proto.AggregateRequest`

4. **Do not use packages in filesystem; use them only in file declarations.**

5. **Every `build.gradle.kts` file should include:**
   ```kotlin
   id("buildsrc.convention.kotlin-jvm")
   ```

#### Temporal API
1. Data classes for Temporal API MUST have a default constructor that fills all the fields with default values, but the fields themselves aren't allowed to have default values.

#### Docker

1. Dockerfiles are placed inside the project folder of the corresponding service.
2. The main port for every service is `8000` and described by PORT environment variable, if there is no special var for it.

#### Ports
1. Every service in docker container MUST expose port `8000` (and if needed others sequentially)
2. Every service in docker container MUST expose its ports to the host by number `5000X`
3. Every service running locally MUST listen on port `5500X` (`X` the same as in previous point)

### TLS/SSL Configuration

All services communicate with Temporal using TLS for security. The architecture uses:
- **Direct TLS on temporal-server** - TLS configured via config template
- **Self-signed certificates** for development
- **TLS for all external connections**: Workers → Temporal, UI access, API access

**Certificate Locations:**
- `temporal/certs/ca.cert` - Certificate Authority
- `temporal/certs/cluster.pem` / `cluster.key` - Server certificate/key
- `temporal/certs/client.pem` / `client.key` - Client certificate/key

**Production Setup:**
Replace self-signed certificates in `temporal/certs/` with certificates from a trusted CA.

**Ports:**
- `50000` - Temporal gRPC (TLS)
- `50001` - Temporal HTTP API
- `50080` - API Gateway (Traefik) – HTTP access to /temporal/, /driver/, /assigner/

### Authentication

IFED uses Google OAuth 2.0 for authentication with two complementary services:

#### Auth Architecture

```
┌─────────────────────────────────────────────────────────────────┐
│                        API Gateway (Traefik)                    │
├─────────────────────────────────────────────────────────────────┤
│                                                                 │
│  /temporal/* ──► [oauth-forward] ──► Browser OAuth (cookies)   │
│                                                                 │
│  /driver/*   ──► [oauth-bearer]  ──► JWT token validation      │
│                                                                 │
│  /assigner/* ──► (no auth)       ──► Agent connections         │
│                                                                 │
└─────────────────────────────────────────────────────────────────┘
```

#### OAuth Forward (Browser Authentication)

Used for browser-based access (e.g., Temporal UI):
- Service: `auth/forward/` using [traefik-forward-auth](https://github.com/thomseddon/traefik-forward-auth)
- Flow: Redirects unauthenticated users to Google login, sets session cookie
- Protected routes: `/temporal/*`, `/_oauth`

#### OAuth Bearer (API Authentication)

Used for CLI/API access with JWT tokens:
- Service: `auth/bearer/` using [oauth2-proxy](https://oauth2-proxy.github.io/oauth2-proxy/)
- Flow: Validates `Authorization: Bearer <token>` header against Google OIDC
- Protected routes: `/driver/*`
- Authentication is triggered lazily when the server returns 401; the CLI then initiates the device flow

### Testing

**Prerequisites:** Generate TLS certificates first (see Quick Start step 1)

1. Run `Infra [docker]` for external infrastructure services setup
2. Run `Agents [dev]` – for spawning two agents with [local configuration](agent/hive/src/main/resources/simulation.yaml) that will try to connect to Assigner
3. Run `Assigner [dev]` if you want to test a task assigning logic (requires: p. 1)
4. Run `Executor [dev]` if you want to test aggregation logic (requires: p. 1)
5. Run `Driver [dev]` if you want to test driver logic (requires: p. 1)

- [Temporal UI](https://localhost:50007) (HTTPS with self-signed certificate)

### Performance Testing

Performance tests are excluded from normal test runs. Use `-Pinclude.performance` to enable them.

**In-process server performance** (executor activities, no sandbox — no Docker required):
```bash
./gradlew :executor:core:test --tests "ServerPerformanceTest" -Pinclude.performance
```

**Sandbox server performance** (executor activities through sandbox worker processes — no Docker required):
```bash
./gradlew :engine:factory:sandbox:server:test --tests "SandboxServerPerformanceTest" -Pinclude.performance
```

**In-process Kotlin agent performance** (no Docker required):
```bash
./gradlew :engine:kotlin:agent:test --tests "AgentPerformanceTest" -Pinclude.performance
```

**Sandbox Kotlin agent performance** (through sandbox worker processes — no Docker required):
```bash
./gradlew :engine:factory:sandbox:agent:test --tests "SandboxAgentPerformanceTest" -Pinclude.performance
```

**PyTorch agent performance** (native libs required):
```bash
./gradlew :engine:pytorch:agent:copyLibtorchDeps  # build native libs (first time only)
./gradlew :engine:pytorch:agent:test --tests "PytorchAgentPerformanceTest" -Pinclude.performance
```

**Full system end-to-end** (requires Docker — Temporal + GCS emulator):
```bash
./gradlew :driver:server:test --tests "PerformanceTest" -Pinclude.performance
```

**All performance tests at once:**
```bash
./gradlew :engine:pytorch:agent:copyLibtorchDeps  # ensure native libs
./gradlew test -Pinclude.performance
```

## Tools

### TFF Tools

**[Plan Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/plan_tool.cc)** –
Encodes/decodes TFF-formatted plans to/from JSON.

**[Checkpoint Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/checkpoint_tool.cc)** –
Encodes/decodes TFF-formatted states to/from JSON.

**[JNI Tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/java/src/tool/org/jetbrains/tff/engine/JniTool.java)** – Performs prepare/aggregation/finalize of TFF states by TFF plan.

### Agent Tools
**Agent Hive**
Provides an ability to run many local agents from many populations with many datasets
For command-line:
1. Build: ```./gradlew :agent:hive:shadowJar```
2. Prepare:
    ```
    java -jar ./agent/hive/build/libs/agent-hive-shadowJar-1.0.0-all.jar prepare 0.0.14 agent-bin
    ```
3. Start:
    ```
    export POPULATION_BASE_DIR="/Users/yuraaka/work/ifed/pop1"
    export SERVER_ENDPOINT="http://localhost:1234"
    java -jar ./agent/hive/build/libs/agent-hive-shadowJar-1.0.0-all.jar start agent-bin
    ```

# Deploy

## Prerequisites

1. Install and configure gcloud CLI:
   ```bash
   gcloud config set account <your-login>@jetbrains.com
   gcloud auth login
   gcloud auth application-default login
   gcloud auth application-default set-quota-project jetbrains-fed-compute
   ```

2. Configure kubectl to connect to the target cluster:
   ```bash
   # Staging
   gcloud container clusters get-credentials ifed-stgn --zone europe-west4-a --project jetbrains-fed-compute
   # Production
   gcloud container clusters get-credentials ifed-prod --zone europe-west4-a --project jetbrains-fed-compute
   ```

3. Ensure Helm is installed.

## Environments

The cluster has two environments with identical service topology:

| Env  | Cluster     | Domain              | Terraform           | Helm dir     |
|------|-------------|---------------------|---------------------|--------------|
| stgn | `ifed-stgn` | `stgn.ifed.jbf.app` | `infra/stgn/`       | `*/stgn/`    |
| prod | `ifed-prod` | `ifed.jbf.app`      | `infra/prod/`       | `*/prod/`    |

Every prod-targeted `upgrade.sh`/`uninstall.sh` runs a **preflight check** that refuses to proceed unless the current kubectl context refers to the `ifed-prod` cluster. Prod deploys do not build images locally — they promote a tag already pushed by a stgn deploy (see below) — so the operator's branch and working tree are not checked.

To bypass the preflight in an emergency, set `IFED_PROD_SKIP_PREFLIGHT=1` (noisy warning, use sparingly).

### Prod deploy model: promote from stgn

`*/prod/upgrade.sh` never builds a container image. It reads an image tag and verifies that tag exists in the artifact registry, then `helm upgrade`s prod to that tag:

- **Auto-discover (no arg):** the script queries the stgn cluster (via a tempfile `KUBECONFIG`, so your prod context is not disturbed) and promotes whatever image is currently running in stgn for that service.
- **Explicit tag:** `./driver/prod/upgrade.sh main-a1b2c3d4` — use when you need to pin a specific build.

If the requested image isn't in the registry, the script aborts before touching prod — deploy to stgn first.

For `agent/hive/prod/upgrade.sh`, the pytorch native-deps bundle is promoted the same way, via `gsutil -m rsync -r gs://ifed-stgn-deps/ gs://ifed-prod-deps/` (no local rebuild).

## Infrastructure (Terraform)

Infrastructure is managed via Terraform in the `infra/` directory.

**Initialize Terraform backend:**
```bash
./infra/stgn/init.sh   # or ./infra/prod/init.sh
```

**Apply infrastructure changes:**
```bash
./infra/stgn/apply.sh  # or ./infra/prod/apply.sh
```

Terraform manages the infrastructure shell (GCP service accounts, secrets, networking, cluster) but **not secret values**. Sensitive data is set once via `gcloud` and persists across Terraform applies.

**Setting OAuth credentials** (one-time, or when rotating):
```bash
# Staging
echo '{"client_id":"<id>","client_secret":"<secret>","allowed_email_domain":"jetbrains.com","cookie_secret":"<cookie-secret>"}' | \
  gcloud secrets versions add ifed-stgn-oauth-credentials --data-file=- --project=jetbrains-fed-compute
# Production
echo '{"client_id":"<id>","client_secret":"<secret>","allowed_email_domain":"jetbrains.com","cookie_secret":"<cookie-secret>"}' | \
  gcloud secrets versions add ifed-prod-oauth-credentials --data-file=- --project=jetbrains-fed-compute
```

After setting the secret, sync it to Kubernetes by redeploying `auth/forward`:
```bash
./auth/forward/stgn/upgrade.sh   # or ./auth/forward/prod/upgrade.sh
```

## Services

Each service has deployment scripts in its `stgn/` and `prod/` directories. Staging:

| Service       | Deploy                           | Uninstall                        |
|---------------|----------------------------------|----------------------------------|
| Temporal      | `./temporal/stgn/upgrade.sh`     | `./temporal/stgn/uninstall.sh`   |
| Driver        | `./driver/stgn/upgrade.sh`       | `./driver/stgn/uninstall.sh`     |
| Assigner      | `./assigner/stgn/upgrade.sh`     | `./assigner/stgn/uninstall.sh`   |
| Executor      | `./executor/stgn/upgrade.sh`     | `./executor/stgn/uninstall.sh`   |
| API Gateway   | `./api-gate/stgn/upgrade.sh`     | `./api-gate/stgn/uninstall.sh`   |
| OAuth Forward | `./auth/forward/stgn/upgrade.sh` | -                                |
| OAuth Bearer  | `./auth/bearer/stgn/upgrade.sh`  | -                                |
| OAuth API Key | `./auth/apikey/stgn/upgrade.sh`  | `./auth/apikey/stgn/uninstall.sh`|
| Agent Hive    | `./agent/hive/stgn/upgrade.sh`   | `./agent/hive/stgn/uninstall.sh` |

Production (same commands, `prod/` instead of `stgn/`):

| Service       | Deploy                           | Uninstall                        |
|---------------|----------------------------------|----------------------------------|
| Temporal      | `./temporal/prod/upgrade.sh`     | `./temporal/prod/uninstall.sh`   |
| Driver        | `./driver/prod/upgrade.sh`       | `./driver/prod/uninstall.sh`     |
| Assigner      | `./assigner/prod/upgrade.sh`     | `./assigner/prod/uninstall.sh`   |
| Executor      | `./executor/prod/upgrade.sh`     | `./executor/prod/uninstall.sh`   |
| API Gateway   | `./api-gate/prod/upgrade.sh`     | `./api-gate/prod/uninstall.sh`   |
| OAuth Forward | `./auth/forward/prod/upgrade.sh` | -                                |
| OAuth Bearer  | `./auth/bearer/prod/upgrade.sh`  | -                                |
| OAuth API Key | `./auth/apikey/prod/upgrade.sh`  | `./auth/apikey/prod/uninstall.sh`|
| Agent Hive    | `./agent/hive/prod/upgrade.sh`   | `./agent/hive/prod/uninstall.sh` |

### Deploying a Service

```bash
./<service>/stgn/upgrade.sh [image-tag]
```

The upgrade script:
1. Generates an image tag from the current git branch and commit (or uses the provided tag)
2. Builds and pushes the Docker image if it doesn't exist in the registry
3. Deploys using Helm with atomic rollback on failure
4. Shows pod status on success or debug info on failure

**Examples:**
```bash
./driver/stgn/upgrade.sh

./executor/stgn/upgrade.sh my-custom-tag
```

### Uninstalling a Service

```bash
./<service>/stgn/uninstall.sh
```

The uninstallation script removes the Helm release and cleans up any associated resources (e.g., secrets for Temporal).

### Rollback to Previous Version

```bash
helm history <service-name>
helm rollback <service-name> <revision> --wait --timeout 5m
```

### Environment Variables

Each service has `stgn/values.yaml` and `prod/values.yaml` files containing environment-specific configuration (replicas, resources, environment variables). Modify these files to change service configuration. Keep the two in sync unless the divergence is intentional.

### Deployment Order

For a fresh cluster (substitute `prod` for `stgn` when bringing up production), deploy services in this order:
1. Infrastructure (`./infra/stgn/apply.sh`)
2. Temporal (`./temporal/stgn/upgrade.sh`)
3. Core services: Driver, Assigner, Executor (can be deployed in parallel)
4. Auth services: OAuth Forward, OAuth Bearer, OAuth API Key (can be deployed in parallel)
5. API Gateway (`./api-gate/stgn/upgrade.sh`)
6. Agent Hive (optional, `./agent/hive/stgn/upgrade.sh`)

For **prod**, managed SSL certificates will stay in `PROVISIONING` until `ifed.jbf.app` resolves to the load balancer IP printed by `terraform output load_balancer`. Register that A record with the DNS provider before expecting HTTPS traffic to work.

### Namespace

By default, all services deploy to the `default` namespace. Override with the `NAMESPACE` environment variable:
```bash
NAMESPACE=staging ./driver/stgn/upgrade.sh
```

## Exploitation
- Connect to Temporal DB (staging):
```
cloud-sql-proxy --port=15432 jetbrains-fed-compute:europe-west4:stgn-temporal & \
PGPASSWORD=$(gcloud secrets versions access latest --secret=stgn-temporal-postgres-password --project=jetbrains-fed-compute) \
   psql -h 127.0.0.1 -p 15432 -U postgres
```
- Connect to Temporal DB (production):
```
cloud-sql-proxy --port=15432 jetbrains-fed-compute:europe-west4:prod-temporal & \
PGPASSWORD=$(gcloud secrets versions access latest --secret=prod-temporal-postgres-password --project=jetbrains-fed-compute) \
   psql -h 127.0.0.1 -p 15432 -U postgres
```

## Tech Debt

- Artifacts encryption
- Artifacts compression
- Metrics
- Traces
- Setup [Temporal visibility](https://docs.temporal.io/self-hosted-guide/visibility)
- In Assigner API: auth/client token as JWT
- Agent auth with JWT + JB tokens (see legacy impl)
- Handle cancels for tasks and assignments with proper cleanup
- Run-as-new for Iterations to allow bigger populations
- Make assign-to-submit timeout smarter (OR wait for a new agent protocol)
- Make DDoS protection: rate-limiting on assigner
- Create heartbeat callback for execution engine aggregate fun
- Test the case, when a client receives a non-zero state (current tests don't do it)
- Use GraalVM for all the service images
- [Replace JNI with WASM](https://jetbrains.team/blog/Using_Native_Libraries%2A_in_Java_Without_JNI%3A_The_GraalWasm_Approach) (currently block by TFF build fail)
- Implement abort handling for the agent session: clean the agent state on it, send explicit unsubscribe signal to iteration workflow.
- Implement execution isolation on the server and agent side: spawn low-privilege process Isolator, which will run JVM and JNI
- Cleanup task work dir after completion
- Cache plans locally in executor
- Multi-level aggregation as in ODP
- Read state size filter from a task (not globally)
- Collect errors of execution from the agents and if they are the same from all (or majority) of agents -- fail the task
- Change Sequence to Flow in the aggregation/federate function
- Implement Dataset API
- Add Api Gate to docker compose and Intellij Configurations
- Work with infra services only from terraform (even for those that are in k8s): place them in infra/...
- for task generate a Gradle project with tests (prefilled) and build jar and run tests using it (it will allow developing big tasks in IDE), all the description moves to autogenerated README.md in the root; add to Gradle tasks for simulating, local run, stgn run, etc.
- add to 'ifed agent' a --instance flag – how many instances of the agent should be spawned (for testing purposes)
