# IFED datastore

[IFED](../../README.md) / [Docs](../README.md) / [Features](../../README.md#features) / IFED datastore

The native typed storage layer for distributed agents. Backed by Chronicle Queue. Agents push typed records via the JVM SDK using a `@Dataset`-annotated class; the store handles schema versioning, retention, and on-disk layout. JVM-only — there is no Python push API.

## How to use

Annotate a data class on the agent side:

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

In the plan, declare a matching record class following the `<Name>Record` convention (`UserActionsRecord` for `@Dataset(name = "UserActions")`). Field names and types are validated strictly at runtime; extras are ignored, missing fields produce a clear error, plan defaults are optional.

For local simulation, build a datastore from a YAML spec via `ifed data store datasets.yaml` and reference it in `simulation.yaml`:

```yaml
- datasets:
    - path: './datasets'
      name: Iris
      format: ifed
```

## Example

[pytorch-ifed-store](../../examples/pytorch-ifed-store/README.md) — `ifed data store` workflow with a parquet source.

## Reference

- [Agent SDK](../dev/agent-sdk.md) — `@Dataset` annotation, `agent.dataset<T>()`, retention.
- [Kotlin datasets](../tasks/kotlin/datasets.md) — `<Name>Record` convention.
- [`ifed data`](../cli/data.md) — `store`, `list`, `info`, `read` subcommands.

## See also

- [Schema versioning](schema-versioning.md) — version is a deterministic hash of the schema.
- [Parquet](parquet.md), [Safetensors](safetensors.md) — alternative non-managed sources.
