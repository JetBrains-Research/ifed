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
ifed task run my_task --server http://localhost:50004

# Remote — `prod` and `stgn` are built-in aliases; any URL also works.
ifed task run my_task --server prod
ifed task run my_task --server stgn

# Seed iteration 1 from a directory, then write results to a directory
ifed task run my_task --in ./seed --out ./results

# Don't block until completion
ifed task run my_task --no-wait

# Keep simulation temp files
ifed task run my_task --no-cleanup

# Disable TUI
ifed task run my_task --plain
```

`--in` and `--out` are directories.

- `--in <dir>` is passed to the plan's `init(dir)` callback at compile time. Without `--in`, `init` receives `None`.
- `--out <dir>` is where the plan's `export(state, dir)` writes after the task completes. If the plan defines no `export`, the raw `result.state` blob lands in `--out` instead.

See [viewing results](../tasks/viewing-results.md) for the `export` flow.

## `task play`

Compile the plan and run its `test()` function in a single process. No infrastructure.

```bash
ifed task play my_task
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
ifed task wait <task-id> --server http://localhost:50004 --out ./results
ifed task wait <task-id> --plain
```

`--out` runs the plan's `export(state, dir)` into the named directory once the task terminates, same as on `task run`.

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
- [Tasks: viewing results](../tasks/viewing-results.md) — `export`/`--out`, `status`, `wait`.
- [Tasks: troubleshooting](../tasks/troubleshooting.md) — interpreting `task status` errors.
- [`ifed agent`](agent.md) — log sharing setup for `task logs`.
