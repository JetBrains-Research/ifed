# Iris Classification

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Iris Classification

A "hello world" federated learning example: train a neural network to classify
Iris flowers into 3 species using Federated Averaging (FedAvg).

## Setup

Run `ifed task init .` to install the IFED PyTorch environment from your default
server (prod). Use `ifed task init . --server stgn` to target staging instead.

The tool installs a server-defined set of allowed PyTorch packages into a shared
venv at `~/.ifed/pytorch/venv`. Your `<task>/.venv` is a symlink to it for IDE
auto-detection. Switching between prod and stgn re-initializes the shared venv.

`pyproject.toml` exists only for IDE auto-detection. Dependencies are managed
by the tool via the server's catalog — do not add a `[project.dependencies]`
section here.

## What This Demonstrates

- **Basic federated workflow**: the full init → prepare → federate → aggregate → finalize cycle
- **FedAvg aggregation**: model weights from multiple agents are averaged each round
- **SGD optimizer** with momentum for local training
- **Cross-entropy loss** for multi-class classification
- **Remote dataset**: Iris data loaded from a HuggingFace URL

## Architecture

**Model** — A 2-layer MLP (`IrisClassifier`):
```
Input (4 features via data: Iris) → Linear(4, 16) → ReLU → Linear(16, 3) → Output (3 classes)
```

The model's `forward(self, data: Iris)` receives the Iris dataset as a typed
parameter. Fields are accessed as `data.sepal_length`, `data.sepal_width`, etc.
The `loss(self, output, data: Iris)` method accesses `data.species` for the
target labels.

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
is loaded from HuggingFace and split evenly across 2 simulated agents (~75
records each).

| Field | Type | Description |
|-------|------|-------------|
| `sepal_length` | float32 | Sepal length in cm |
| `sepal_width` | float32 | Sepal width in cm |
| `petal_length` | float32 | Petal length in cm |
| `petal_width` | float32 | Petal width in cm |
| `species` | int64 | Class label (0, 1, or 2) |

## Running

```bash
# Local smoke test
ifed task test .

# Simulation with hive agents
ifed task run .
```

## See also

- [PyTorch model](../../docs/tasks/pytorch/model.md) — signature-driven binding, `loss()` method.
- [PyTorch datasets](../../docs/tasks/pytorch/datasets.md) — `Dataset` subclasses with `field()`.
- [Federate config](../../docs/tasks/pytorch/federate-config.md) — optimizer choices.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
