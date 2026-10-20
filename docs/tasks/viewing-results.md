# View and save results

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Results

## PyTorch: save results in your script

`task.result()` returns the final state in Python. Training results contain `params` and `metrics`; a collection plan returns the reducer's own state type.

See [run and retrieve a task](pytorch/running.md) for saving results and attaching later. A [session](pytorch/sessions.md) exposes the latest iteration through its Future and `session.result()`.

To inspect metrics across iterations, write each session result to local [TensorBoard event files](metrics-backends.md#export-to-tensorboard-locally), or configure remote [Trackio reporting](metrics-backends.md#pytorch).

## Kotlin: download the result with the CLI

```bash
ifed task run my_task --output ./results
ifed task run my_task --resume <task-id> --output ./results
```

The CLI writes the downloaded result and invokes the plan's export callback when provided. `--resume` reopens an existing remote task; it does not create a new one. See the [CLI reference](../cli/task.md#task-run) for output behavior.

## Status during the run

Both engines expose remote task status:

```bash
ifed task status <task-id> --server https://ifed.example.org
```

Use the task's original server. The status includes iteration progress and agent failure counts. `--plain` selects simple output.

## Logs from agents

When agent log sharing is enabled:

```bash
ifed task logs <task-id>
ifed task logs <task-id> --follow
```

See [CLI task commands](../cli/task.md) for log access and filtering. For failures, start with [troubleshooting](troubleshooting.md); platform maintainers can inspect the [log pipeline](../dev/log-pipeline.md).
