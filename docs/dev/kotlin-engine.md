# Kotlin engine

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Kotlin engine

The Kotlin engine ([`engine/kotlin/`](../../engine/kotlin/)) loads compiled `Plan.kt` via reflection and serializes states with dynamically-built protobuf descriptors.

## Compilation

`Plan.kt` is compiled to a regular JAR via the Kotlin Gradle plugin invoked from the tool. The output is `runs/<run-id>/plan.jar` containing top-level functions and the data classes they reference.

## Reflection-based plan loading

At engine init, the Kotlin engine:

1. Loads `plan.jar` via a child `URLClassLoader`.
2. Reflects to find the top-level functions: `init`, `prepare`, `federate`, `aggregate`, `finalize`, `test`.
3. From each function's signature, derives:
   - State types (`ServerState`, `AgentState`, `InterState`, `AggrState`).
   - Record types — `Sequence<XxxRecord>` parameters in `federate`. Each becomes a dataset binding with name = stripped suffix (`SelfTestRecord` → `SelfTest`).
4. Caches the reflective handles for reuse across iterations.

## Dynamic protobuf serialization

States cross process boundaries (server ↔ agent, sandbox proxy) as protobuf. The engine generates a protobuf descriptor on the fly from each state's data-class shape:

- Each property → a numbered field with the appropriate protobuf type.
- `List<Double>`, `List<Float>` → repeated fields.
- Nested data classes → nested messages.

The descriptor is built once per state class via `DynamicMessage.Builder`, then used for serialization both ways. Schema evolution is best-effort — adding fields with default values is safe; renaming or reordering is not.

## Virtual datasets

Transformers (`companion object { fun make(record: SourceRecord): TransformedRecord? }`) and generators (`fun make(): SyntheticRecord?`) are discovered via reflection on each record class's companion object. The engine invokes them record-by-record (transformers) or until they return `null` (generators), capped at `IFED_GENERATOR_LIMIT`.

## Agent engine

The Kotlin agent engine ([`engine/kotlin/agent/`](../../engine/kotlin/)) materializes the dataset (typically from the local datastore via `agent.dataset<T>()`) into a `Sequence<XxxRecord>` and passes it to the reflected `federate` function. The result is serialized back through the dynamic protobuf descriptor.

## Server engine

The server engine ([`engine/kotlin/server/`](../../engine/kotlin/)) calls `init`, `prepare`, `aggregate`, `finalize` analogously — pure reflection over the loaded plan JAR.

## Errors

When the user plan throws:

- `IllegalArgumentException` from `require(...)` → classified as `INVALID_CONFIG`.
- `IllegalStateException("No versions for ...")` → `DATASET_UNAVAILABLE`.
- Anything else → `UNKNOWN`.

See [`ErrorClassifier`](error-reporting.md).

## See also

- [Engine factories](engine-factories.md) — Inproc / Sandbox dispatch.
- [Kotlin plan](../tasks/kotlin/plan.md) — user-facing surface.
- [Agent SDK](agent-sdk.md) — `@Dataset` and `agent.dataset<T>()`.
