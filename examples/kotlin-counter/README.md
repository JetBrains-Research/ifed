# Distributed Counter

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Distributed Counter

A "hello world" for the **Kotlin engine**: a distributed counter that sums
record values across multiple agents using federated aggregation.

## What This Demonstrates

- **Kotlin engine basics**: data classes for state, top-level functions for callbacks
- **Dataset access via `Sequence<Record>`**: the `federate()` function receives typed records
- **State flow**: init → prepare → federate → aggregate → finalize lifecycle
- **Inline dataset**: Counts data defined with `values` in `simulation.yaml`

## How the Kotlin Engine Works

Unlike PyTorch (which trains neural networks), the Kotlin engine executes
arbitrary stateless computations. You define data classes for state and
top-level functions for each federated callback:

```kotlin
// State types
data class ServerState(val totalCount: Int)
data class AgentState(val runningTotal: Int)
data class InterState(val previousTotal: Int)
data class AggrState(val sumOfAgents: Int)

// Dataset record
data class CountsRecord(val count: Int)

// Callbacks
fun init(): ServerState
fun prepare(serverState: ServerState): Pair<AgentState, InterState>
fun federate(state: AgentState, counts: Sequence<CountsRecord>): AgentState
fun aggregate(agentStates: Sequence<AgentState>): AggrState
fun finalize(aggrState: AggrState, interState: InterState): ServerState
```

Key differences from PyTorch:
- No model definition or training loop
- Records are plain `data class` (not `Dataset` subclasses)
- Dataset parameters are `Sequence<XxxRecord>` — the dataset name is inferred
  from the type (e.g., `CountsRecord` → dataset name "Counts")
- No `forward()`/`loss()` — the `federate()` function directly processes data
- The plan file lives at `src/main/kotlin/Plan.kt`

## Federated Flow

```
Server                              Agents (×2)
  │                                    │
  ├─ init()                            │
  │  └─ totalCount = 0                 │
  │                                    │
  ├─ prepare()                         │
  │  └─ send AgentState(0) ─────────▶  │
  │                                    ├─ federate()
  │                                    │  └─ sum local Counts records
  │  ◀── return AgentState(sum) ───────┤
  │                                    │
  ├─ aggregate()                       │
  │  └─ sum all agent totals           │
  │                                    │
  ├─ finalize()                        │
  │  └─ add to running total           │
  │                                    │
  └─ (repeat for 2 iterations)         │
```

## Example Execution

With the default simulation data (`[5, 3, 7]` for each of 2 agents):

| Step | Value | Explanation |
|------|-------|-------------|
| `init()` | `totalCount = 0` | Start with zero |
| `prepare()` | `AgentState(0)`, `InterState(0)` | Split state |
| Agent 1 `federate()` | `runningTotal = 15` | 5 + 3 + 7 |
| Agent 2 `federate()` | `runningTotal = 15` | 5 + 3 + 7 |
| `aggregate()` | `sumOfAgents = 30` | 15 + 15 |
| `finalize()` | `totalCount = 30` | 0 + 30 |
| *(iteration 2)* | `totalCount = 60` | 30 + 30 |

## File Structure

```
kotlin-counter/
├── type                         # Contains "KOTLIN"
├── task.yaml                    # Task configuration
├── simulation.yaml              # Dataset and agent setup
├── build.gradle.kts             # Gradle build with ifed task shortcuts
├── settings.gradle.kts          # Gradle project settings
├── README.md
└── src/main/kotlin/Plan.kt      # The plan (required path for Kotlin engine)
```

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [Kotlin plan](../../docs/tasks/kotlin/plan.md) — function signatures, state types.
- [Kotlin datasets](../../docs/tasks/kotlin/datasets.md) — `<Name>Record` convention.
- [Concepts](../../docs/concepts.md) — federated lifecycle.
