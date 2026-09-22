# Viewing results

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Viewing results

A task's result is the final iteration's `ServerState`.

## PyTorch: save results in your script

`task.result()` returns the decoded state. Use ordinary Python to write weights, metrics,
or other output:

```python
import torch

with ifed.submit(plan, datastore) as task:
  state = task.result()
torch.save(state.params, "model.pt")
```

A client-driven session exposes its latest state through `session.result()`. Each
`session.step()` returns a Future whose `result()` is that iteration's state.

To reopen an existing task, build the local plan and pass its task ID as `attach_to`:

```python
with ifed.submit(plan, datastore, attach_to=task_id) as task:
  state = task.result()
torch.save(state.params, "model.pt")
```

Use `ifed.session(..., attach_to=task_id)` for client-driven tasks. See the
[SDK reference](pytorch/sdk-reference.md) for cancellation and attachment behavior.

## Kotlin: download the result with the CLI

`--output <dir>` names the directory for the raw `result.state` artifact:

```bash
ifed task run my_task --output ./results
ifed task run my_task --resume <task-id> --output ./results
```

`--resume` waits for the existing task and downloads its result without creating another task.
It requires a remote server; `--server simulation` is not supported because the simulated
stack lives only as long as the process that started it.

## Status during the run

```bash
ifed task status <task-id>                   # prod, the default server
ifed task status <task-id> --server stgn
```

Returns a snapshot of the task's progress (current iteration, errors-so-far, terminal state). Use `--plain` for one-line output suitable for scripting.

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
- [Server callbacks](pytorch/server-callbacks.md) — initialization, iteration callbacks, and reading results.
- [Troubleshooting](troubleshooting.md) — what error categories surface in `task status`.
