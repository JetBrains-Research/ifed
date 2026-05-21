# Viewing results

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Viewing results

After a task completes you have a binary protobuf state file. The `ifed task view` command deserializes it using the plan's view logic.

## Status during the run

```bash
ifed task status <task-id> --server http://localhost:15004
```

Returns a snapshot of the task's progress (current iteration, errors-so-far, terminal state). Use `--plain` for one-line output suitable for scripting.

## Wait for completion

```bash
ifed task wait <task-id> --server http://localhost:15004 --out result.state
```

Blocks until the task terminates. Renders the live TUI panel by default; `--plain` disables it.

## View the final state

```bash
ifed task view <task-name> ./result.state
```

Loads the result file, deserializes via the plan's logic, and pretty-prints. Useful when the result is a complex dataclass tree.

## Logs from agents

If agents were started with `--share-log`, their task-scoped logs flow into Cloud Logging:

```bash
ifed task logs <task-id>                  # all entries
ifed task logs <task-id> --follow         # tail in real time
ifed task logs <task-id> --since 30m --limit 50
```

GCP project is auto-detected from `gcloud config`. Override with `--project <id>` or `GOOGLE_CLOUD_PROJECT`. See [CLI: agent](../cli/agent.md) for sharing setup, and [log pipeline](../dev/log-pipeline.md) for internals.

## See also

- [CLI: task](../cli/task.md) — every flag.
- [Running tasks](running.md) — how to launch one.
- [Troubleshooting](troubleshooting.md) — what error categories surface in `task status`.
