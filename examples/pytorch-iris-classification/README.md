# Iris Classification

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Iris Classification

A "hello world" federated learning example: train a neural network to classify
Iris flowers into 3 species using Federated Averaging (FedAvg).

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **Basic federated workflow**: the full init → prepare → federate → aggregate → finalize cycle
- **FedAvg aggregation**: model weights from multiple agents are averaged each round
- **SGD optimizer** with momentum for local training
- **Cross-entropy loss** for multi-class classification
- **Per-round metrics**: accuracy tracked in agent-local buffers and reported via `dump()`
- **Local parquet dataset**: `iris.parquet`, fetched once by `setup.sh`

## Architecture

**Model** — A 2-layer MLP (`IrisClassifier`), a subclass of `FederatedModel`:
```
Input (4 features) → Linear(4, 16) → ReLU → Linear(16, 3) → Output (3 classes)
```

`source(self, data: Iris)` turns the `Iris` dataset into a tensor dict; here it
just returns `data.tensors()`. `forward(self, data: Dict[str, torch.Tensor])`
reads each field as `data['sepal_length']`, `data['sepal_width']`, etc.
`loss(self, output, data: Dict[str, torch.Tensor])` reads `data['species']` for
the target labels. Training config (flow, optimizer, evaluation, batch size) is
passed to `super().__init__(...)`.

## Federated Flow

```
Server                          Agents (×2)
  │                                │
  ├─ init()                        │
  │  └─ random model weights       │
  │                                │
  ├─ prepare()                     │
  │  └─ send weights to agents ──▶ │
  │                                ├─ federate()
  │                                │  └─ train 1 epoch on local Iris data
  │  ◀── return updated weights ───┤
  │                                │
  ├─ aggregate()                   │
  │  └─ FedAvg: average weights    │
  │                                │
  ├─ finalize()                    │
  │  └─ bump round counter         │
  │                                │
  └─ (repeat for 3 iterations)     │
```

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `population` | `/hive` | Restricts to local agent-hive agents |
| `cardinality` | 2 | Two agents participate per round |
| `iterations` | 3 | Three federated rounds |
| `optimizer` | SGD (lr=0.01, momentum=0.9) | Standard choice for small models |
| `batch_size` | 32 | Default batch size |
| `local_epochs` | 1 | One pass over local data per round |

## Dataset

The [Iris dataset](https://huggingface.co/datasets/hitorilabs/iris) (150 records)
is downloaded once by `setup.sh` into a local `iris.parquet`, then split evenly
across 2 simulated agents (~75 records each). The `Iris` dataset declares its schema with field descriptors:
`Float()` for the four measurements, `Integer()` for the label.

| Field | Descriptor | Type | Description |
|-------|------------|------|-------------|
| `sepal_length` | `Float()` | float32 | Sepal length in cm |
| `sepal_width` | `Float()` | float32 | Sepal width in cm |
| `petal_length` | `Float()` | float32 | Petal length in cm |
| `petal_width` | `Float()` | float32 | Petal width in cm |
| `species` | `Integer()` | int64 | Class label (0, 1, or 2) |

## Running

```bash
# Local smoke test
ifed task play .

# Simulation with hive agents
ifed task run . --server simulation
```

## See also

- [PyTorch model](../../docs/tasks/pytorch/model.md) — `FederatedModel`, `source()`/`forward()`/`loss()`.
- [PyTorch datasets](../../docs/tasks/pytorch/datasets.md) — `Dataset` subclasses with field descriptors.
- [Federate config](../../docs/tasks/pytorch/federate-config.md) — optimizer choices.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
