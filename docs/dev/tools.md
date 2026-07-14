# Tools

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Tools

Auxiliary utilities used during development and operations.

## Agent Hive

[`agent/hive/`](../../agent/hive/) lets you spawn many local agents from many populations with many datasets — used by simulation and integration tests.

Build:

```bash
./gradlew :agent:hive:shadowJar
```

Prepare (downloads agent native deps):

```bash
java -jar ./agent/hive/build/libs/agent-hive-shadowJar-1.0.0-all.jar prepare 0.0.14 agent-bin
```

Start:

```bash
export POPULATION_BASE_DIR="/path/to/populations"
export IFED_SERVER_ENDPOINT="http://localhost:1234"
java -jar ./agent/hive/build/libs/agent-hive-shadowJar-1.0.0-all.jar start agent-bin
```

The hive reads a YAML simulation file (default [`agent/hive/src/main/resources/simulation.yaml`](../../agent/hive/src/main/resources/simulation.yaml)) and spawns one agent per spec.

## See also

- [Testing](testing.md) — Agent Hive used by integration tests.
- [Build](build.md) — `:tool:shadowJar`.
- [Architecture](architecture.md) — where Agent Hive sits.
