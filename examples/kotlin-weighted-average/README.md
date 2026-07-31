# Weighted Average

[IFED](../../README.md) / [Examples](../../docs/examples/README.md) / Weighted Average

Computes a federated average across agents with **asymmetric data distribution**
— one agent has 2 records, the other has 5. Demonstrates custom aggregation
logic in the Kotlin engine.

## What This Demonstrates

- **Custom aggregation**: the `aggregate()` function implements averaging (not just summing)
- **Asymmetric data distribution**: agents have different amounts of data
- **Separate simulation specs**: each agent gets its own dataset definition in `simulation.yaml`
- **Multi-iteration convergence**: 3 rounds show how the average stabilizes

## Why Asymmetric Data Matters

In real federated learning, agents rarely have equal amounts of data. An agent
with 1,000 samples should contribute more to the global model than an agent
with 10 samples. This example shows the pattern for handling that.

The simulation config defines two separate agent specs with different data:

```yaml
# Agent 1: small dataset (2 records, mean = 15)
- datasets:
    - name: Counts
      values:
        - count: 10
        - count: 20

# Agent 2: large dataset (5 records, mean = 300)
- datasets:
    - name: Counts
      values:
        - count: 100
        - count: 200
        - count: 300
        - count: 400
        - count: 500
```

## Aggregation Strategy

Each agent computes its **local mean**. The server then averages the agent
means:

```
Agent 1: mean(10, 20) = 15.0
Agent 2: mean(100, 200, 300, 400, 500) = 300.0
Server:  average(15.0, 300.0) = 157.5
```

In a production scenario, you could implement true weighted aggregation by
having agents report their dataset size alongside the computed value, then
weighting proportionally in `aggregate()`.

## Federated Flow

```
Server                              Agents
  │                                    │
  ├─ init()                            │
  │  └─ weightedAverage = 0.0          │
  │                                    │
  ├─ prepare()                         │
  │  └─ send previous average ───────▶ │
  │                                    │
  │                              Agent 1 (2 records):
  │                                ├─ compute mean(10, 20) = 15.0
  │                              Agent 2 (5 records):
  │                                ├─ compute mean(100..500) = 300.0
  │                                    │
  │  ◀── return local means ───────────┤
  │                                    │
  ├─ aggregate()                       │
  │  └─ average(15.0, 300.0) = 157.5   │
  │                                    │
  ├─ finalize()                        │
  │  └─ store average, bump round      │
  │                                    │
  └─ (repeat for 3 iterations)         │
```

## File Structure

```
kotlin-weighted-average/
├── type                         # Contains "KOTLIN"
├── task.yaml                    # 3 iterations, 2 agents
├── simulation.yaml              # Asymmetric data (2 vs 5 records)
├── build.gradle.kts             # Gradle build with ifed task shortcuts
├── settings.gradle.kts          # Gradle project settings
├── README.md
└── src/main/kotlin/Plan.kt
```

## Running

```bash
ifed task play .
ifed task run . --server simulation
```

## See also

- [Kotlin plan](../../docs/tasks/kotlin/plan.md) — custom `aggregate()`.
- [Concepts](../../docs/concepts.md) — `aggregate` step in the lifecycle.
- [kotlin-counter](../kotlin-counter/) — simpler aggregation.
