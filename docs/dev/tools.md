# Tools

[IFED](../../README.md) / [Docs](../README.md) / [Dev](README.md) / Tools

Auxiliary utilities used during development and operations.

## Agent Hive

[`agent/hive/`](../../agent/hive/) lets you spawn many local agents from many populations with many datasets — used by simulation and integration tests.

Build:

```bash
./gradlew :agent:hive:shadowJar
```

Start:

```bash
export IFED_SERVER_ENDPOINT="http://localhost:1234"
export IFED_HIVE_CONFIG="/path/to/agents.yaml"
java -jar ./agent/hive/build/libs/agent-hive-*-all.jar start
```

`IFED_HIVE_CONFIG` selects a YAML file of agent specifications. Without it, the hive uses the bundled [public demo config](../../agent/hive/src/main/resources/simulation.yaml). The Agent SDK resolves and downloads the matching PyTorch bridge from the server during startup; the archive is cached and checked against the checksum returned by the server.

For Kubernetes, create a ConfigMap whose `agents.yaml` key contains the agent specifications, then set the Helm value `agentConfig.existingConfigMap` to its name. The chart mounts the file at `/etc/ifed/agents.yaml` and sets `IFED_HIVE_CONFIG`. Leave the value empty to use the bundled demos.

## See also

- [Testing](testing.md) — Agent Hive used by integration tests.
- [Build](build.md) — `:tool:shadowJar`.
- [Architecture](architecture.md) — where Agent Hive sits.
