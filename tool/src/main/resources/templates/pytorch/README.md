# PyTorch Federated Task

## How It Works

A federated task runs for N iterations. Each iteration follows this cycle:

```
                          init()
                             │
                             ▼
                   ╔═══════════════════╗
          ┌───────►║   ServerState     ║
          │        ╚═════════╤═════════╝
          │                  │
          │             prepare()
          │                  │
          │        ┌─────────┴─────────┐
          │        ▼                   ▼
          │   ┌──────────┐       ┌──────────┐
          │   │AgentState│       │InterState│
          │   └─────┬────┘       └─────┬────┘
          │         │                  │
          │     ┌───┴────┐             │
          │     ▼        ▼             │
          │federate() federate()       │
          │     │        │             │
          │     └───┬────┘             │
          │         ▼                  │
          │     aggregate()            │
          │         │                  │
          │         ▼                  │
          │   ┌──────────┐             │
          │   │AggrState │             │
          │   └────┬─────┘             │
          │        │                   │
          │        └─────────┬─────────┘
          │                  ▼
          │               finalize()
          │                  │
          │                  ▼
          │       ╔═══════════════════╗
          └───────║   ServerState'    ║───► or done → Result
 (next iteration) ╚═══════════════════╝
```

- `init` runs once; subsequent iterations start from `prepare`
- `federate()` is the agent-side training loop — it runs your model's `forward()` with the optimizer and loss from `task.yaml`. You don't write the training loop yourself
- Data never leaves agent devices, only updated model weights are shared

## plan.py — Model, Callbacks, and Datasets

### Dataset Records

Define dataset records as `@dataclass` classes. Class name convention: `<DatasetName>Record`.
Fields marked with `field()` are dataset columns; use `field(shape=[...])` for multidimensional tensors:

```python
@dataclass
class IrisRecord:
  sepal_length: torch.Tensor = field()
  sepal_width: torch.Tensor = field()
  species: int = field()
```

### Virtual Datasets (Transformers)

A transformer builds a new dataset from an existing one, record by record.
Define a `@classmethod make(cls, r: BaseRecord)` on a new record class.
Return `None` to filter out a record. Non-`field()` class attributes persist as state across calls:

```python
@dataclass
class TransformedRecord:
  features: torch.Tensor = field(shape=[4])
  label: int = field()

  accepted: int = 0  # state: persists across calls

  @classmethod
  def make(cls, r: IrisRecord) -> "Optional[TransformedRecord]":
    if r.sepal_length.item() < 0:
      return None  # filter out this record
    cls.accepted += 1
    return cls(
      features=torch.stack([r.sepal_length, r.sepal_width, r.petal_length, r.petal_width]),
      label=r.species,
    )
```

### Virtual Datasets (Generators)

A generator produces synthetic data from scratch — no base dataset required.
Return `None` to stop generating:

```python
@dataclass
class SyntheticRecord:
  x: torch.Tensor = field(shape=[4])
  label: torch.Tensor = field()

  counter: int = 0
  limit: int = 200

  @classmethod
  def make(cls) -> "Optional[SyntheticRecord]":
    if cls.counter >= cls.limit:
      return None  # stop generating
    cls.counter += 1
    return cls(x=torch.randn(4), label=torch.randint(0, 3, ()))
```

### Multi-Dataset

`federate_config()` can reference fields from multiple record classes.
Datasets are truncated to the smallest size and input tensors are horizontally
concatenated:

```python
@dataclass
class FeaturesRecord:
  x: torch.Tensor = field(shape=[4])

@dataclass
class LabelsRecord:
  label: int = field()

def federate_config() -> FederateConfig:
  return FederateConfig(
    inputs=[FeaturesRecord.x],
    target=LabelsRecord.label,
    loss=Loss.CrossEntropy(),
    optimizer=Optimizer.Sgd(lr=0.01),
  )
```

In `test()`, pass each dataset as a keyword argument:

```python
result = federate(Model, state, config, Features=feat_data, Labels=label_data)
```

### Model

Define exactly **one** `nn.Module` subclass. It must be
**TorchScript-compatible** — use only
[TorchScript-supported operations](https://pytorch.org/docs/stable/jit.html)
in `forward()`:

```python
class MyModel(nn.Module):
  def __init__(self):
    super().__init__()
    self.fc1 = nn.Linear(4, 16)
    self.fc2 = nn.Linear(16, 3)

  def forward(self, x: torch.Tensor) -> torch.Tensor:
    x = torch.relu(self.fc1(x))
    return self.fc2(x)
```

### Custom Loss

To use a custom loss instead of the built-in one from `federate_config()`, add a
`loss` method to your model. It receives the raw batch tensors and must return a
scalar loss. When present, the `loss` setting in `federate_config()` is ignored:

```python
  def loss(self, inputs: torch.Tensor, target: torch.Tensor) -> torch.Tensor:
    output = self.forward(inputs)
    ce = torch.nn.functional.cross_entropy(output, target)
    reg = 0.01 * self.fc1.weight.norm()
    return ce + reg
```

### Callbacks

These functions run on the server and control how state flows through the
diagram above. Each state is a flat `dict[str, Tensor | int | float | str]`:

| Function | Signature | Purpose |
|----------|-----------|---------|
| `init()` | `() -> ServerState` | Initial global model state |
| `prepare(server_state)` | `ServerState -> (AgentState, InterState)` | Split into per-agent weights + server-side metadata |
| `aggregate(agent_states)` | `list[AgentState] -> AggrState` | Combine agent results (e.g., FedAvg) |
| `finalize(aggr_state, inter_state)` | `(AggrState, InterState) -> ServerState` | Produce next iteration's server state |

## task.yaml — Training and Task Configuration

### Task Parameters

| Parameter | Default | Description |
|-----------|---------|-------------|
| `population` | `/` | Population URI (e.g., `/jetbrains/nightly`) |
| `cardinality` | `2` | Agents per iteration |
| `iterations` | `2` | Total federated rounds |
| `version` | `*` | Agent version: exact `"251.0.0"` or range `"251.0.0..252.0.0"` |
| `assignSeparation.iterationDelta` | `0` | Min iterations before same agent can participate again |

### Dataset Schema

```yaml
datasets:
  - name: iris
    minCount: 1
    schema:
      sepal_length: float32
      sepal_width: float32
      petal_length: float32
      petal_width: float32
      species: int64
input: [sepal_length, sepal_width, petal_length, petal_width]
target: species
```

Supported types: `float32`, `float64`, `int32`, `int64`. For multidimensional
fields use a shape suffix: `float32[28,28]`, `int64[10]`.

### Virtual (Builder) Datasets

A **builder** transforms or generates datasets at training time. Define a
`@torch.jit.script` function in `plan.py` with signature
`def transform(base_row: Dict[str, Tensor]) -> Dict[str, Tensor]`:

```yaml
datasets:
  - name: features
    builder: compute_features    # function in plan.py
    base:
      name: raw_data             # physical dataset to transform
    schema:
      feature: float32[128]
      label: int64
```

A **generator** produces data from scratch (no base dataset):

```yaml
  - name: synthetic
    builder: generate_data
    schema:
      x: float32[10]
```

Builders are compiled to TorchScript at plan creation time and run on agent
devices before the training loop. The training loop receives the builder output
as a regular safetensors dataset.

### Training Parameters

These control the `federate()` step — the automatic training loop on each agent.

| Parameter | Description |
|-----------|-------------|
| `optimizer.type` | `SGD`, `Adam`, or `AdamW` |
| `optimizer.lr` | Learning rate |
| `optimizer.momentum` | SGD only (default: 0.0) |
| `optimizer.weight_decay` | All optimizers (default: 0.0, AdamW default: 0.01) |
| `optimizer.beta1` | Adam/AdamW only (default: 0.9) |
| `optimizer.beta2` | Adam/AdamW only (default: 0.999) |
| `loss` | `CrossEntropyLoss`, `MSELoss`, or `BCEWithLogitsLoss` (ignored if model defines `compute_loss`) |
| `local_epochs` | Local training epochs per federated iteration |
| `batch_size` | Mini-batch size |

## Running Your Task

Three stages, from fastest feedback to production:

### Quick Start

```bash
make test       # Run test() — single-process smoke test
make simulate   # Full local simulation with agents
make stgn       # Run against staging server
make prod       # Run against production server
```

These are shortcuts for the `ifed` CLI commands below.

### 1. Local Test

```bash
ifed test <task-name>
```

Runs the `test()` function from `plan.py` — a single-process smoke test with
synthetic data you define yourself. No infrastructure needed.

### 2. Simulation

```bash
ifed task run <task-name>
```

Launches a full IFED stack locally and runs the task end-to-end with simulated
agents. This validates the complete pipeline: orchestration, artifact transfer,
agent assignment, and training.

Agents are configured in `simulation.yaml`:

```yaml
- datasets:
    - name: iris
      schema: { sepal_length: float32, sepal_width: float32, ... }

      # Data source — pick one:
      url: 'https://example.com/data.parquet'
      # path: '/local/data.safetensors'
      # values: [{sepal_length: 5.1, sepal_width: 3.5, ...}]
  split: true          # partition dataset across agents
  instances: 2         # number of simulated agents
```

### 3. Remote Server

```bash
ifed task run <task-name> --server URL
```

Submits the task to a remote IFED server where real agents (e.g., IDE instances)
participate with their actual private data.

## Documentation

- [IFED README](https://github.com/JetBrains-Research/ifed/blob/main/README.md)
- [PyTorch TorchScript](https://pytorch.org/docs/stable/jit.html)
- [safetensors](https://huggingface.co/docs/safetensors/)
