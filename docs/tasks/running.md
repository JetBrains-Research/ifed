# Running tasks

[IFED](../../README.md) / [Docs](../README.md) / [Tasks](README.md) / Running

## PyTorch

Run your Python script directly:

```bash
uv run python plan.py
```

The [PyTorch execution guide](pytorch/running.md) covers local and remote runs, authentication, progress, cancellation and attachment. Use [sessions](pytorch/sessions.md) to control iterations yourself.

## Kotlin smoke test

```bash
ifed task play my_task
```

This compiles `Plan.kt` and runs its `test()` function.

## Local simulation

For Kotlin:

```bash
ifed task run my_task --server simulation
```

The CLI starts a local stack and the agents described by [simulation.yaml](simulation-yaml.md). Use `--no-cleanup` to retain simulation files for diagnosis. Python repository examples provide their own `./run.sh simulation` launcher; see [examples](../examples/README.md).

## Remote server

For Kotlin:

```bash
ifed login --server https://ifed.example.org
ifed task run my_task --server https://ifed.example.org
```

Set `IFED_SERVER` if you want a default URL for remote commands. Check that matching agents and datasets exist with [`ifed browse`](../cli/browse.md). Settings are in [task.yaml](task-yaml.md); explicit CLI flags override them.

## TUI vs `--plain`

Kotlin `task run` displays a live task panel. `--plain` uses simpler terminal output. `--no-wait` submits without waiting; `--resume <task-id>` reopens a remote task. See [CLI task reference](../cli/task.md) for all options and [results](viewing-results.md) for output files.
