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
./gradlew ifedTest

# Run end-to-end in a local simulation
./gradlew ifedSimulate

# Run against staging
./gradlew ifedStgn
```

Equivalent CLI commands:

```bash
ifed task test .
ifed task run .
ifed task run . --server URL
ifed task view . PATH
```

## Documentation

For the full Kotlin engine guide — plan signatures, dataset records, virtual datasets, pitfalls — see `docs/tasks/kotlin/` in the IFED repository:

https://github.com/JetBrains-Research/ifed/tree/main/docs/tasks/kotlin
