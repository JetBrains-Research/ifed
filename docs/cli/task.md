# `ifed task`

[IFED](../../README.md) / [Docs](../README.md) / [CLI](README.md) / task

The `task` namespace bundles every task-related operation: scaffolding, running, monitoring.

## `task kotlin`

Create a Kotlin DSL task scaffold.

```bash
ifed task kotlin my_task
```

## `task pytorch`

Create a PyTorch task scaffold.

```bash
ifed task pytorch my_task
```

## `task run`

Execute a task in simulation or against a remote server.

```bash
# Simulation (default — embedded Temporal + simulated agents)
ifed task run my_task

# Local driver (with HTTP storage env vars)
IFED_STORAGE_TYPE=http \
IFED_STORAGE_HTTP_ENDPOINT=http://localhost:50003 \
ifed task run my_task --server http://localhost:15004

# Remote — `prod` and `stgn` are built-in aliases; any URL also works.
ifed task run my_task --server prod
ifed task run my_task --server stgn

# Seed iteration 1 from a directory, then write results to a directory
ifed task run my_task --input ./seed --output ./results

# Don't block until completion
ifed task run my_task --no-wait

# Re-attach to an already-running task and wait for its result
ifed task run my_task --server prod --resume <task-id> --output ./results

# Keep simulation temp files
ifed task run my_task --no-cleanup

# Disable TUI
ifed task run my_task --plain
```

`--input` and `--output` are directories.

- `--input <dir>` is passed to the plan's `init(dir)` callback at compile time. Without `--input`, `init` receives `None`.
- `--output <dir>` is where the plan's `export(state, dir)` writes after the task completes. If the plan defines no `export`, the raw `result.state` blob lands in `--output` instead.

`--resume <task-id>` attaches to a task that already exists on `--server` instead of creating a new one: it skips upload and creation, renders the same live panel until the task finishes, then downloads the result and runs `export`. The task directory is still required — its plan is compiled locally to run `export`. `--resume` needs `--server`; it has no meaning in simulation. Use it when an earlier `task run` (or `--no-wait`) detached before the task completed.

See [viewing results](../tasks/viewing-results.md) for the `export` flow.

## `task play`

Compile the plan and run its `__main__` block in a single process. No infrastructure.

```bash
ifed task play my_task
```

PyTorch's eager `federate()` runs end-to-end against synthetic data; Kotlin's `test()` invokes your callbacks directly.

## `task status`

```bash
ifed task status <task-id> --server http://localhost:15004
ifed task status <task-id> --plain         # one-line output
```

Shows current iteration, error counts by category, and terminal state.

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
- [Tasks: viewing results](../tasks/viewing-results.md) — `export`/`--output`, `status`, `--resume`.
- [Tasks: troubleshooting](../tasks/troubleshooting.md) — interpreting `task status` errors.
- [`ifed agent`](agent.md) — log sharing setup for `task logs`.
