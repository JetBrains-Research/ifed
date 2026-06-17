# Viewing results

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Viewing results

A task's result is the final iteration's `ServerState`. You decide what comes out of it by defining a module-level `export(state, dir)` in the plan. `export` runs in the tool after the task completes; it receives the final `ServerState` and writes whatever files it wants into `dir`. Point `dir` at a directory with `--out`.

## Define `export`

```python
import json, os

def export(state: ServerState, dir) -> None:
  with open(os.path.join(str(dir), "stats.json"), "w") as f:
    json.dump({"vocabs": dict(state.vocabs), "scale": dict(state.scale)}, f, indent=2)
```

`export` is optional. If the plan defines no `export`, the raw `result.state` blob lands in `--out` instead.

See the [trigger example](../../../examples/trigger/prepare/server.py) — its `export` writes `stats.json`, which the follow-up training task then reads as a data asset.

## Run with `--out`

`--out <dir>` names the directory `export` writes into. It works on `task run` and `task wait`:

```bash
ifed task run my_task --out ./results
ifed task wait <task-id> --server http://localhost:15004 --out ./results
```

After the run, `./results` holds whatever `export` produced (`stats.json` above) — or the raw state blob if the plan defines no `export`.

## Status during the run

```bash
ifed task status <task-id> --server http://localhost:15004
```

Returns a snapshot of the task's progress (current iteration, errors-so-far, terminal state). Use `--plain` for one-line output suitable for scripting.

## Wait for completion

```bash
ifed task wait <task-id> --server http://localhost:15004 --out ./results
```

Blocks until the task terminates, then runs `export` into `./results`. Renders the live TUI panel by default; `--plain` disables it.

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
- [Server callbacks](pytorch/server-callbacks.md) — `init` and `export` in the plan lifecycle.
- [Troubleshooting](troubleshooting.md) — what error categories surface in `task status`.
