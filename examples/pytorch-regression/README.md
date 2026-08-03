# Linear Regression

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Linear Regression

Federated linear regression that predicts **sepal_width from sepal_length**
using the Iris dataset. Demonstrates regression (as opposed to classification)
with the Adam optimizer and MSE loss.

## Setup

For editor support, run `uv sync` to create a user-managed `.venv`.

`ifed task run .` creates or reuses the task-local `.venv` for tool execution.
For local simulation, service files live under `~/.ifed/pytorch/env/sim/`.
Use `ifed task run . --server stgn` to run against staging.

Dependencies in `pyproject.toml` are checked against the target catalog when the task runs.

## What This Demonstrates

- **Regression task** (as opposed to classification)
- **Adam optimizer** for local training
- **MSE loss** (mean squared error) for continuous targets
- **Multiple iterations** (5 rounds) to observe convergence

## Architecture

**Model** — A single linear layer (`LinearModel`):
```
Input (sepal_length) → Linear(1, 1) → Output (predicted sepal_width)
```

The model learns a linear relationship between sepal length and sepal width.

## Federated Flow

Each of the 5 iterations:
1. **prepare** — send current model weights to agents
2. **federate** — each agent trains 2 local epochs (Adam, lr=0.01) on their Iris data
3. **aggregate** — FedAvg: average the updated weights
4. **finalize** — store averaged weights for next round

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `optimizer` | Adam (lr=0.01) | Adaptive learning rate, good for regression |
| `local_epochs` | 2 | Two passes over local data per round |
| `batch_size` | 32 | Standard batch size for Iris |
| `iterations` | 5 | Enough rounds to see convergence |

## Dataset

The Iris dataset (150 records) from HuggingFace, split across 2 agents.
The model uses `sepal_length` as input and `sepal_width` as target.

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [PyTorch model](../../docs/tasks/pytorch/model.md) — `loss()` method (MSE here).
- [Federate config](../../docs/tasks/pytorch/federate-config.md) — Adam optimizer.
- [pytorch-iris-classification](../pytorch-iris-classification/) — classification counterpart.
