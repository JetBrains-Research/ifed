# Kotlin Multi-Dataset

Demonstrates using **multiple datasets** in a single Kotlin federated task.
The `federate()` function receives multiple `Sequence` parameters, one per
dataset.

## What This Demonstrates

- **Multiple Sequence parameters**: `federate(state, train: Sequence<TrainRecord>, valid: Sequence<ValidRecord>)`
- **Automatic dataset mapping**: dataset names inferred from record class names
- **Separate schemas**: each dataset has its own field types
- **Independent processing**: training and validation data handled separately

## How Multi-Dataset Works in Kotlin

Add multiple `Sequence<XxxRecord>` parameters to the `federate()` function:

```kotlin
data class TrainRecord(val value: Int)
data class ValidRecord(val score: Double)

fun federate(
  state: AgentState,
  train: Sequence<TrainRecord>,
  valid: Sequence<ValidRecord>,
): AgentState {
  val trainSum = train.sumOf { it.value.toDouble() }
  val validSum = valid.sumOf { it.score }
  return AgentState(trainSum = trainSum, validSum = validSum)
}
```

### Dataset Name Resolution

IFED infers dataset names from the record class, removing the "Record" suffix:

| Parameter Type | Dataset Name |
|---------------|-------------|
| `Sequence<TrainRecord>` | **Train** |
| `Sequence<ValidRecord>` | **Valid** |
| `Sequence<SelfTestRecord>` | **SelfTest** |
| `Sequence<MyDataRecord>` | **MyData** |

These names must match the `name:` field in `simulation.yaml`.

### Kotlin vs PyTorch Multi-Dataset

| Aspect | Kotlin | PyTorch |
|--------|--------|---------|
| Binding | `Sequence<XxxRecord>` params in `federate()` | Typed params in `forward()`/`loss()` |
| Name resolution | Class name minus "Record" suffix | Dataset class name directly |
| Processing | Direct iteration in `federate()` | Automatic batching by training loop |

## Datasets

**Train** (4 records):
| Field | Type | Description |
|-------|------|-------------|
| `value` | int32 | Training metric |

**Valid** (4 records):
| Field | Type | Description |
|-------|------|-------------|
| `score` | float64 | Validation score |

Both are split across 2 agents (2 records each).

## Running

```bash
ifed task test .
ifed task run .
```
