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

PyTorch tasks now run directly as Python scripts: from the task directory, use
`uv run python plan.py` and call `ifed.submit()` or `ifed.session()` in the script.
`ifed task run` supports Kotlin tasks only.

Execute a task against a remote server or in a local simulation.

`--server` defaults to `prod`, so a bare `ifed task run my_task` submits a real task to production. Pass `--server simulation` to run the whole stack locally instead — embedded Temporal plus the agents declared in [`simulation.yaml`](../tasks/simulation-yaml.md).

```bash
# Production (the default server)
ifed task run my_task

# Local simulation — embedded Temporal + simulated agents
ifed task run my_task --server simulation

# Staging — `prod` and `stgn` are built-in aliases; any URL also works.
ifed task run my_task --server stgn

# Local driver (with HTTP storage env vars)
IFED_STORAGE_TYPE=http \
IFED_STORAGE_HTTP_ENDPOINT=http://localhost:15003 \
ifed task run my_task --server http://localhost:15004

# Seed iteration 1 from a directory, then write results to a directory
ifed task run my_task --input ./seed --output ./results

# Don't block until completion
ifed task run my_task --no-wait

# Re-attach to an already-running task and wait for its result
ifed task run my_task --resume <task-id> --output ./results

# Keep simulation temp files
ifed task run my_task --server simulation --no-cleanup

# Disable TUI
ifed task run my_task --plain

# Override task.yaml fields from the command line
ifed task run my_task --cardinality 10 --iterations 5 --gpu true --runtime-version "2.*"
```

`simulation` is accepted by `task run` only. Any other command given `--server simulation` fails with `'simulation' runs a local stack and is only supported by 'ifed task run'`.

`--input` and `--output` are directories.

- `--input <dir>` is where the plan compiles: the model's `__init__`, `init()` and the callbacks read their files relative to it. Without `--input`, that is the task directory (or `task.yaml`'s `init:`).
- `--output <dir>` is where the plan's `export(state, dir)` writes after the task completes. If the plan defines no `export`, the raw `result.state` blob lands in `--output` instead.

`--resume <task-id>` attaches to a task that already exists on `--server` instead of creating a new one: it skips upload and creation, renders the same live panel until the task finishes, then downloads the result and runs `export`. The task directory is still required — its plan is compiled locally to run `export`. `--resume` needs a remote server; combining it with `--server simulation` fails, because a simulated stack ends with the run that started it. Use it when an earlier `task run` (or `--no-wait`) detached before the task completed.

`--no-cleanup` applies to simulation only; it keeps the temp files a `--server simulation` run would otherwise delete.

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
ifed task status <task-id>                              # production, the default server
ifed task status <task-id> --server stgn
ifed task status <task-id> --server http://localhost:15004
ifed task status <task-id> --plain                      # one-line output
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
