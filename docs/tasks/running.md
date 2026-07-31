# Running tasks

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Running tasks

Three modes, fastest feedback first.

## Smoke test (no infrastructure)

```bash
ifed task play <task>
```

Compiles the plan and runs it in a single process. PyTorch runs the plan's `__main__` block — an eager-mode `federate()` (driven by `play()`) that mirrors the C++ training loop closely enough to catch logic bugs. Kotlin's `test()` invokes your callbacks directly.

## Local simulation

```bash
ifed task run <task> --server simulation
```

Spins up an embedded Temporal server, the IFED services (driver, assigner, executor, artifact storage), and the agents from `simulation.yaml`. The full pipeline runs locally — orchestration, artifact transfer, agent assignment, training. Useful for end-to-end validation.

`--server` defaults to `prod`, so omitting it submits a real task to production. Simulation must be asked for by name.

Common flags:

```bash
ifed task run my_task --no-wait        # don't block until completion
ifed task run my_task --no-cleanup     # keep simulation temp files for debugging
ifed task run my_task --output ./results  # run the plan's export() into ./results
ifed task run my_task --plain          # disable TUI, single-line carriage-return output
```

For the full flag list see [CLI: task](../cli/task.md).

Anything your plan code writes to stdout during simulation appears in your terminal — see [Kotlin: tracing during simulation](kotlin/plan.md#tracing-during-simulation) and [PyTorch: tracing during simulation](pytorch/server-callbacks.md#tracing-during-simulation).

## Remote server

```bash
ifed task run <task>              # prod, the default server
ifed task run <task> --server stgn
```

Submits the task to a remote IFED server where real (non-simulated) agents participate with their actual private data. `prod` and `stgn` are built-in aliases; any HTTPS URL also works.

Before submitting, check that enough matching agents are actually connected with [`ifed browse`](../cli/browse.md) — it counts available agents by population, version, engine, and hardware, the same dimensions a task matches on.

For a local driver endpoint, set storage env vars:

```bash
IFED_STORAGE_TYPE=http \
IFED_STORAGE_HTTP_ENDPOINT=http://localhost:15003 \
ifed task run my_task --server http://localhost:15004
```

## TUI vs `--plain`

`ifed task run` (and `ifed task run --resume <task-id>`) renders a Mordant-framed live-updating panel showing iteration progress and aggregated error categories while it waits. When `--plain` is set, or the terminal is non-interactive, it falls back to single-line carriage-return output plus a compact error summary at the end.

## See also

- [Viewing results](viewing-results.md) — `export`/`--output`, `--resume`, `status`.
- [CLI: browse](../cli/browse.md) — check available agents before submitting.
- [CLI: task](../cli/task.md) — every flag in detail.
- [Troubleshooting](troubleshooting.md) — error categories and remediation.
- [task.yaml](task-yaml.md) — `iterations`, `cardinality`, etc.
- [simulation.yaml](simulation-yaml.md) — agents that get spawned in simulation.
