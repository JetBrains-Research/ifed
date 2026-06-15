# Tools

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Tools

Auxiliary utilities used during development and operations.

## TFF tools

The TFF engine ([`engine/tff/`](../../engine/tff/)) integrates with the JetBrains TensorFlow Federated build. Tooling lives in the [tensorflow-federated repo](https://github.com/JetBrains-Research/tensorflow-federated):

- **[Plan tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/plan_tool.cc)** — encodes/decodes TFF-formatted plans to/from JSON.
- **[Checkpoint tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/cc/tools/checkpoint_tool.cc)** — encodes/decodes TFF-formatted states to/from JSON.
- **[JNI tool](https://github.com/JetBrains-Research/tensorflow-federated/blob/main/engine/java/src/tool/org/jetbrains/tff/engine/JniTool.java)** — performs prepare/aggregate/finalize on TFF states by TFF plan.

These are external to the IFED tree but exercise the same TFF native binaries shipped with the IFED engine.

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
