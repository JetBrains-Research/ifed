# Multi-File Kotlin Plan

Demonstrates that a Kotlin plan can be split across multiple `.kt` files
under `src/main/kotlin/`. The IFED Kotlin engine concatenates every
`.kt` file in that directory into one compilation unit, so cross-file
references resolve at the package level with no explicit imports.

## Layout

```
kotlin-multi-file/
└── src/main/kotlin/
    ├── Plan.kt        # entry point — state types + server callbacks + test()
    ├── Model.kt       # agent-side federate() function
    └── Datasets.kt    # record types
```

`Model.kt` references `AgentState` (defined in `Plan.kt`) and
`CountsRecord` (defined in `Datasets.kt`) directly:

```kotlin
fun federate(state: AgentState, counts: Sequence<CountsRecord>): AgentState {
  val localSum = counts.sumOf { it.count }
  return AgentState(runningTotal = state.runningTotal + localSum)
}
```

No imports needed — they share the same package scope after compilation.

## Why split a plan?

For small plans, a single `Plan.kt` is fine. Multi-file becomes useful
when the plan grows large enough that scrolling through one file is
noisy: extracting record types, server-side state, and agent-side
compute into their own files lets the file structure mirror the
layered architecture.

## Running

```bash
ifed task play .                      # eager smoke test (runs Plan.kt:test())
ifed task run . --server simulation   # simulate locally
ifed task run . --server https://ifed.example.org # run against a federation
```
