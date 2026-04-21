# Multi-Dataset

Demonstrates using **multiple datasets** in a single federated task. The model's
input features come from one dataset while the training labels come from another.

## What This Demonstrates

- **Multiple datasets**: `federate_config()` references fields from both `FeaturesRecord` and `LabelsRecord`
- **Signature-driven data binding**: model receives datasets as typed parameters in `forward()`/`loss()`
- **Dataset alignment**: records are matched by index across datasets
- **Inline data**: both datasets defined with `values` in `simulation.yaml`

## How Multi-Dataset Works

Define multiple `Dataset` subclasses and reference them as typed parameters in
the model's `forward()` and `loss()` methods:

```python
class Features(Dataset):
  x0 = field(float)
  x1 = field(float)

class Labels(Dataset):
  label = field(int)

class MultiInputModel(nn.Module):
  def forward(self, features: Features, labels: Labels) -> torch.Tensor:
    x = torch.stack([features.x0, features.x1], dim=1)
    return self.fc(x)

  def loss(self, output: torch.Tensor, labels: Labels) -> torch.Tensor:
    return F.cross_entropy(output, labels.label.long())
```

Datasets are bound to model parameters by type annotations. At training time,
records are aligned by index: the i-th Features record is paired with the i-th
Labels record. If the datasets have different sizes, they are truncated to the
smallest.

In the `test()` function, pass datasets as keyword arguments matching the
dataset class names:
```python
federate(MultiInputModel, agent_state, Features=features, Labels=labels)
```

## Architecture

**Model** — A 2-layer classifier taking 2 features from the Features dataset:
```
Input (x0, x1 from Features) → Linear(2, 8) → ReLU → Linear(8, 3) → Output (3 classes)
```

The target label comes from the separate Labels dataset.

## Datasets

Two separate datasets, both using inline values:

**Features** (6 records):
| Field | Type | Description |
|-------|------|-------------|
| `x0` | float32 | First feature |
| `x1` | float32 | Second feature |

**Labels** (6 records):
| Field | Type | Description |
|-------|------|-------------|
| `label` | int32 | Class label (0, 1, or 2) |

Both are split across 2 agents (3 records each).

## Running

```bash
ifed task test .
ifed task run .
```
