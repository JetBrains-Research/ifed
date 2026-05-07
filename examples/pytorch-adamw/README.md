# AdamW Optimizer

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / AdamW Optimizer

A deeper Iris classifier using the **AdamW optimizer** with weight decay,
multiple local epochs, and a tuned batch size. Shows how to configure training
hyperparameters for better convergence.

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

- **AdamW optimizer** with decoupled weight decay regularization
- **Weight decay**: `weight_decay=0.01` prevents overfitting by penalizing large weights
- **Multiple local epochs**: `local_epochs=3` — each agent trains 3 passes over its data per round
- **Smaller batch size**: `batch_size=16` for finer gradient updates
- **Deeper model**: 3-layer MLP (vs 2 layers in the basic example)

## AdamW vs Adam vs SGD

| Optimizer | Key Property | When to Use |
|-----------|-------------|-------------|
| **SGD** | Simple gradient descent with optional momentum | Small models, well-understood landscapes |
| **Adam** | Adaptive learning rates per parameter | General-purpose, good defaults |
| **AdamW** | Adam + decoupled weight decay | When you want regularization with adaptive LR |

AdamW applies weight decay directly to the parameters rather than through the
gradient (as L2 regularization would). This produces better generalization,
especially with larger models.

Configure the optimizer in the model's `federate()` staticmethod:

```python
class DeeperClassifier(nn.Module):
  @staticmethod
  def federate() -> FederateConfig:
    return FederateConfig(
      optimizer=Optimizer.AdamW(lr=0.001, weight_decay=0.01),
      local_epochs=3,
      batch_size=16,
    )

# Available optimizer classes:
# Optimizer.Sgd(lr=0.01, momentum=0.0, weight_decay=0.0)
# Optimizer.Adam(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.0)
# Optimizer.AdamW(lr=0.001, beta1=0.9, beta2=0.999, weight_decay=0.01)
```

## Architecture

**Model** — A 3-layer MLP (`DeeperClassifier`):
```
Input (4) → Linear(4, 32) → ReLU → Linear(32, 16) → ReLU → Linear(16, 3) → Output
```

This is deeper than the basic example (which uses 2 layers). The additional
depth benefits from AdamW's adaptive learning rates and weight decay to prevent
overfitting.

## Hyperparameter Tuning

| Parameter | Value | Effect |
|-----------|-------|--------|
| `lr` | 0.001 | Lower than SGD (0.01) — AdamW's adaptive rates make this sufficient |
| `weight_decay` | 0.01 | Light regularization to prevent overfitting |
| `local_epochs` | 3 | More local computation per round — improves convergence speed |
| `batch_size` | 16 | Smaller batches = noisier but more frequent gradient updates |

**Trade-off**: More `local_epochs` means faster convergence per round but
increases the risk of client drift (agents diverging from each other). For
Iris (a small, simple dataset) this is not a concern.

## Dataset

Same Iris dataset as the basic example, loaded from HuggingFace and split
across 2 agents.

## Running

```bash
ifed task test .
ifed task run .
```

## See also

- [Federate config](../../docs/tasks/pytorch/federate-config.md) — AdamW, weight decay, `local_epochs`.
- [PyTorch model](../../docs/tasks/pytorch/model.md) — custom `loss()` method.
- [pytorch-iris-classification](../pytorch-iris-classification/) — simpler counterpart.
