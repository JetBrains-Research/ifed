# Kotlin Multi-Dataset

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Kotlin Multi-Dataset

Demonstrates using **multiple datasets** in a single Kotlin federated task.
The `federate()` function receives multiple `Sequence` parameters, one per
dataset.

## What This Demonstrates

- **Multiple Sequence parameters**: `federate(state, iris: Sequence<IrisRecord>, selfTest: Sequence<SelfTestRecord>)`
- **Automatic dataset mapping**: dataset names inferred from record class names
- **Separate schemas**: each dataset has its own field types
- **Independent processing**: Iris features and SelfTest counts handled separately

## How Multi-Dataset Works in Kotlin

Add multiple `Sequence<XxxRecord>` parameters to the `federate()` function:

```kotlin
data class IrisRecord(
  val sepal_length: Double,
  val sepal_width: Double,
  val petal_length: Double,
  val petal_width: Double,
  val species: Int
)

data class SelfTestRecord(
  val count: Int
)

fun federate(
  state: AgentState,
  iris: Sequence<IrisRecord>,
  selfTest: Sequence<SelfTestRecord>,
): AgentState {
  val irisRecords = iris.toList()
  val irisAvg = if (irisRecords.isNotEmpty())
    irisRecords.sumOf { it.sepal_length + it.petal_length } / irisRecords.size
  else 0.0
  val selfTestSum = selfTest.sumOf { it.count }.toDouble()
  return AgentState(localIrisAvg = irisAvg, localSelfTestSum = selfTestSum)
}
```

### Dataset Name Resolution

IFED infers dataset names from the record class, removing the "Record" suffix:

| Parameter Type | Dataset Name |
|---------------|-------------|
| `Sequence<IrisRecord>` | **Iris** |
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

**Iris** (4 records):
| Field | Type | Description |
|-------|------|-------------|
| `sepal_length` | float64 | Sepal length measurement |
| `sepal_width` | float64 | Sepal width measurement |
| `petal_length` | float64 | Petal length measurement |
| `petal_width` | float64 | Petal width measurement |
| `species` | int32 | Class label (0, 1, or 2) |

**SelfTest** (4 records):
| Field | Type | Description |
|-------|------|-------------|
| `count` | int32 | Counter value |

Both are split across 2 agents (2 records each).

## Running

```bash
ifed task test .
ifed task run .
```

## See also

- [Kotlin plan](../../docs/tasks/kotlin/plan.md#multiple-datasets-in-federate) — multi-dataset signature.
- [Kotlin datasets](../../docs/tasks/kotlin/datasets.md) — `<Name>Record` naming.
- [pytorch-multi-dataset](../pytorch-multi-dataset/) — PyTorch counterpart.
