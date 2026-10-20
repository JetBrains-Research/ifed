# Kotlin federated task

A federated learning task using the IFED Kotlin DSL engine.

## File structure

| File                      | Purpose                                               |
|---------------------------|-------------------------------------------------------|
| `src/main/kotlin/Plan.kt` | Kotlin DSL plan (server & agent callbacks).           |
| `task.yaml`               | Task configuration (population, iterations, datasets).|
| `simulation.yaml`         | Simulation agents config.                             |
| `build.gradle.kts`        | Gradle build with `ifed*` task shortcuts.             |
| `settings.gradle.kts`     | Gradle project settings.                              |

## Quick start

```bash
# Run the Plan.kt test() function (smoke test, no infra)
./gradlew play

# Run end-to-end in a local simulation
./gradlew simulate

# Run against a configured federation
IFED_SERVER=https://ifed.example.org ./gradlew remote
```

Equivalent CLI commands:

```bash
ifed task play .
ifed task run . --server simulation
ifed task run . --server https://ifed.example.org
```

## Documentation

For the full Kotlin engine guide — plan signatures, dataset records, virtual datasets, pitfalls — see `docs/tasks/kotlin/` in the IFED repository:

https://github.com/JetBrains-Research/ifed/tree/main/docs/tasks/kotlin
