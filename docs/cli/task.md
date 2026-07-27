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
IFED_STORAGE_HTTP_ENDPOINT=http://localhost:15003 \
ifed task run my_task --server http://localhost:15004

# Remote — `prod` and `stgn` are built-in aliases; any URL also works.
ifed task run my_task --server prod
ifed task run my_task --server stgn

# Seed iteration 1 from a directory, then write results to a directory
ifed task run my_task --input ./seed --output ./results

# Don't block until completion
ifed task run my_task --no-wait

# Re-attach to an already-running task by its server-assigned id and wait for its result
ifed task run my_task --server prod --task <task-id> --output ./results

# Keep simulation temp files
ifed task run my_task --no-cleanup

# Disable TUI
ifed task run my_task --plain

# Override task.yaml fields from the command line
ifed task run my_task --cardinality 10 --iterations 5 --gpu true --runtime-version "2.*"
```

`--input` and `--output` are directories.

- `--input <dir>` is passed to the plan's `init(dir)` callback at compile time. Without `--input`, `init` receives `None`.
- `--output <dir>` is where the plan's `export(state, dir)` writes after the task completes. If the plan defines no `export`, the raw `result.state` blob lands in `--output` instead.

`--task <task-id>` attaches to an existing task; it never creates one. Task ids are assigned by the server — take the id printed by an earlier `task run` (or by `task status`). Upload and creation are skipped, the same live panel renders until the task finishes, then the result is downloaded and `export` runs. If no task with that id exists (or it belongs to someone else), the command fails. The task directory is still required — its plan is compiled locally to run `export`. Use it to re-attach when an earlier `task run` (or `--no-wait`) detached before the task completed. Works on both `--server` and local simulation.

### Config overrides

Every [`task.yaml`](../tasks/task-yaml.md) field has a matching flag. When set, the flag wins; otherwise the file value (or its default) stands. Useful for sweeping a parameter without editing the file.

| Flag | `task.yaml` field |
|------|-------------------|
| `--population` | `population` |
| `--cardinality` | `cardinality` |
| `--version` | `version` |
| `--iterations` | `iterations` |
| `--input` | `init` |
| `--assign-separation` | `assignSeparation.iterationDelta` |
| `--cpu-count` | `cpuCount` |
| `--memory-mb` | `memoryMb` |
| `--disk-available-mb` | `diskAvailableMb` |
| `--gpu` | `gpu` |
| `--gpu-memory-mb` | `gpuMemoryMb` |
| `--sandbox-heap-mb` | `sandboxHeapMb` |
| `--os` | `os` |
| `--arch` | `arch` |
| `--gpu-name` | `gpuName` |
| `--engine-version` | `engineVersion` |
| `--runtime-version` | `runtimeVersion` |

List fields (`--os`, `--arch`, `--gpu-name`, `--engine-version`) take comma-separated values, e.g. `--os linux,macos`. `--gpu` takes an explicit `true`/`false` (`true` forces GPU, `false` forces CPU). `datasets` has no flag — set it in `task.yaml`.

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
- [Tasks: viewing results](../tasks/viewing-results.md) — `export`/`--output`, `status`, `--task`.
- [Tasks: troubleshooting](../tasks/troubleshooting.md) — interpreting `task status` errors.
- [`ifed agent`](agent.md) — log sharing setup for `task logs`.
