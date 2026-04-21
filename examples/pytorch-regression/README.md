# Linear Regression

Federated linear regression that learns the function **y = 2·x0 + 3·x1 + 1**
from data distributed across two agents.

## What This Demonstrates

- **Regression task** (as opposed to classification)
- **Adam optimizer** for local training
- **MSE loss** (mean squared error) for continuous targets
- **Inline dataset**: training data defined directly in `simulation.yaml` using `values`
- **Multiple iterations** (5 rounds) to observe convergence

## Architecture

**Model** — A single linear layer (`LinearModel`):
```
Input (2 features: x0, x1) → Linear(2, 1) → Output (scalar prediction)
```

The model learns weights that approximate `y = 2·x0 + 3·x1 + 1`.

## Federated Flow

Each of the 5 iterations:
1. **prepare** — send current model weights to agents
2. **federate** — each agent trains 2 local epochs (Adam, lr=0.01) on their data partition
3. **aggregate** — FedAvg: average the updated weights
4. **finalize** — store averaged weights for next round

Over 5 rounds the model converges toward the true coefficients (2, 3) and
bias (1).

## Configuration

| Parameter | Value | Why |
|-----------|-------|-----|
| `optimizer` | Adam (lr=0.01) | Adaptive learning rate, good for regression |
| `local_epochs` | 2 | Two passes over local data per round |
| `batch_size` | 8 | Small batches for the small dataset |
| `iterations` | 5 | Enough rounds to see convergence |

## Dataset

Ten synthetic data points for `y = 2·x0 + 3·x1 + 1`, defined inline in
`simulation.yaml` and split across 2 agents (5 records each).

| Field | Type | Description |
|-------|------|-------------|
| `x0` | float32 | First input feature |
| `x1` | float32 | Second input feature |
| `y` | float32 | Target value |

## Running

```bash
ifed task test .
ifed task run .
```
