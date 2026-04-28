# `ifed task`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / task

The `task` namespace bundles every task-related operation: scaffolding, running, monitoring, viewing.

## `task kotlin` / `task kt`

Create a Kotlin DSL task scaffold.

```bash
ifed task kotlin my_task
ifed task kt my_task         # alias
```

## `task pytorch` / `task pt`

Create a PyTorch task scaffold.

```bash
ifed task pytorch my_task
ifed task pt my_task         # alias
```

## `task run`

Execute a task in simulation or against a remote server.

```bash
# Simulation (default — embedded Temporal + simulated agents)
ifed task run my_task

# Local driver (with HTTP storage env vars)
STORAGE_TYPE=http \
STORAGE_HTTP_ENDPOINT=http://localhost:50003 \
ifed task run my_task --server http://localhost:50004

# Staging
ifed task run my_task --server https://stgn.ifed.jbf.app

# Save result
ifed task run my_task --out ./results/my_task.state

# Don't block until completion
ifed task run my_task --no-wait

# Keep simulation temp files
ifed task run my_task --no-cleanup

# Disable TUI
ifed task run my_task --plain
```

## `task test`

Compile the plan and run its `test()` function in a single process. No infrastructure.

```bash
ifed task test my_task
```

PyTorch's eager `federate()` runs end-to-end against synthetic data; Kotlin's `test()` invokes your callbacks directly.

## `task status`

```bash
ifed task status <task-id> --server http://localhost:50004
ifed task status <task-id> --plain         # one-line output
```

Shows current iteration, error counts by category, and terminal state.

## `task wait`

Block until completion. Renders the live TUI panel by default.

```bash
ifed task wait <task-id> --server http://localhost:50004 --out result.state
ifed task wait <task-id> --plain
```

## `task view`

Deserialize and pretty-print the result state file.

```bash
ifed task view my_task ./results/my_task.state
```

## `task logs`

View agent logs for a task from Cloud Logging (when `--share-log` was used).

```bash
ifed task logs <task-id>
ifed task logs <task-id> --follow             # tail in real time
ifed task logs <task-id> --since 30m --limit 50
```

GCP project is auto-detected from `gcloud config`. Override with `--project <id>` or `GOOGLE_CLOUD_PROJECT`.

## See also

- [Tasks: running](../tasks/running.md) — workflow for `task run`.
- [Tasks: viewing results](../tasks/viewing-results.md) — workflow for `task view`/`status`/`wait`.
- [Tasks: troubleshooting](../tasks/troubleshooting.md) — interpreting `task status` errors.
- [`ifed agent`](agent.md) — log sharing setup for `task logs`.
