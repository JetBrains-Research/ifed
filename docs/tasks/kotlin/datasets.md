# Datasets

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [Kotlin](README.md) / Datasets

Kotlin datasets are declared by writing a data class whose name ends with `Record`. The dataset name is the prefix.

## The `<Name>Record` convention

```kotlin
// CountsRecord -> dataset "Counts"
data class CountsRecord(val count: Int)

// IrisRecord -> dataset "Iris", ScoreRecord -> dataset "Score"
data class IrisRecord(val sepal_length: Double, val species: Int)
data class ScoreRecord(val score: Double)
```

Dataset names must be **PascalCase** (start with uppercase). The runtime strips `Record` from the class name to get the dataset name. There is no annotation needed for plan record classes — the convention does the work.

## Field types

Standard Kotlin types are mapped automatically:

| Kotlin           | Wire dtype |
|------------------|------------|
| `Int`            | `int32`    |
| `Long`           | `int64`    |
| `Float`          | `float32`  |
| `Double`         | `float64`  |
| `String`         | `string`   |
| `Byte`, `Short`   | `int8`, `int16` |
| `UByte`, `UShort`, `UInt` | unsigned values with their original widths |
| `Char`           | UTF-16 code unit |
| `Boolean`        | `bool` |
| Enum             | categorical ID in declaration order |

Public dataset writers accept scalar fields and nullable forms only. `ULong`,
containers, and arbitrary objects are rejected when constructing the writer.
See the [agent SDK](../../dev/agent-sdk.md) for PyTorch representations.

## Schema and version matching

Schema is `(field name → dtype)`. When `task.yaml` does not pin `version` for a dataset, all stored versions whose schema is a superset of the plan's record class are concatenated. See [task.yaml: automatic version resolution](../task-yaml.md#automatic-version-resolution) for the canonical rules.

## Pushing data: `@Dataset` and the agent SDK

For real agents (not simulation), data is pushed into a typed dataset via the JVM SDK using a `@Dataset`-annotated class:

```kotlin
import org.jetbrains.ifed.dataset.api.Dataset

@Dataset(name = "UserActions")
data class UserAction(
  val action: String,
  val count: Int,
  val timestamp: Long,
)

val dataset = agent.dataset<UserAction>()
dataset.write(UserAction("click", 5, System.currentTimeMillis()))
```

The plan-side record class (`UserActionsRecord`) and the agent-side annotated class (`UserAction`) must agree on field names and types — name and types are validated at runtime, missing fields produce a clear error, extras are ignored.

For full details see [agent SDK](../../dev/agent-sdk.md).

## See also

- [Plan](plan.md) — using `Sequence<XxxRecord>` parameters in `federate()`.
- [Virtual datasets](virtual-datasets.md) — `companion object { fun make() }`.
- [task.yaml](../task-yaml.md) — `datasets:` requirements.
- [Data sources](../data-sources.md) — populating datasets in simulation.
- [Agent SDK](../../dev/agent-sdk.md) — pushing data from JVM agents.
