# Pitfalls

[IFED](../../../README.md) / [Docs](../../README.md) / [Tasks](../README.md) / [Kotlin](README.md) / Pitfalls

A short list of issues specific to the Kotlin engine.

## PascalCase dataset names

Dataset names must start with an uppercase letter. The runtime infers the name from the record class name by stripping the `Record` suffix:

```kotlin
data class UserActionRecord(...)    // OK - dataset "UserAction"
data class user_action_record(...)  // REJECTED - lowercase first letter
```

If you need a multi-word name, use PascalCase: `data class UserClickEventRecord` → `UserClickEvent`.

## Companion-object state lifetime

`companion object var` fields persist across `make()` calls within one `federate()` round but **reset between iterations** — IFED reloads plan classes for each agent's `federate()` call so generators and transformers always start from a clean state. They are not shared across agents either: every agent runs its plan in its own sandbox worker process.

```kotlin
data class SyntheticRecord(val x: Float) {
  companion object {
    var counter = 0   // resets to 0 at the start of every iteration
    fun make(): SyntheticRecord? {
      if (counter >= 100) return null
      counter++
      return SyntheticRecord(kotlin.random.Random.nextFloat())
    }
  }
}
```

If you need a counter or accumulator that survives across iterations, put it in `AgentState` (sent back to the server each round) or `InterState` (kept locally between rounds). Companion-object state is a per-iteration scratchpad, not durable storage.

## Version pinning vs auto-resolution

`task.yaml` lets you either pin a `datasets[].version` exactly or omit it. The behaviors differ:

- **Omitted version**: the agent finds **all** stored versions whose schema is a superset of the plan's record fields and concatenates them. Useful when datasets evolve over time.
- **Pinned version**: only that exact version is used. Useful for reproducibility.

Common mistake: omitting version, then later adding a field to the plan record class, then being surprised that older stored versions still match. They match because the agent's stored schema is a superset of the new plan schema only if the agent re-wrote with the new fields. Either re-push data or pin the version.

See [task.yaml: automatic version resolution](../task-yaml.md#automatic-version-resolution).

## Field type alignment

If the plan declares `val count: Int` but the agent-side `@Dataset` class declares `val count: Long`, the runtime will reject the match. Field types are validated strictly. The agent's stored schema is the source of truth — fix one or the other.

## See also

- [Plan](plan.md) — function signatures.
- [Datasets](datasets.md) — naming and field types.
- [Virtual datasets](virtual-datasets.md) — `companion object` state.
- [Troubleshooting](../troubleshooting.md) — `DATASET_UNAVAILABLE` and other categories.
